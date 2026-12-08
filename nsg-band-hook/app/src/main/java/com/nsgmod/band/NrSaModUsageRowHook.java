package com.nsgmod.band;

import android.content.res.Resources;
import android.util.Log;

import androidx.annotation.NonNull;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface.Hooker;

/**
 * Adds "16Q Util." and "QPSK Util." percentage rows (PCell + NR SCells) directly below
 * "64Q Util." on the NR-SA CA Matrix DL page (db0), above "Phy. Thput".
 *
 * Uses the same hook architecture as NrSaCsiSnrRowHook:
 *   - db0.k0() intercept (NrSaCsiSnrRowHook) sets a ThreadLocal with the carrier count
 *   - yg0.g0(r31) intercept injects the new rows into the builder
 *
 * v4.8.17 targets: r31 (grid builder; b = element list; M = add label bh0, N = add bar ch0),
 *   xg0 (element base; b = row), bh0 (label: f text, g align, h span), ch0 (bar: g = m8 binding,
 *   f(int color, float max)), l8/m8 (attribute binding: a key, b format, c index).
 *
 * Row positions (per path, after SACAMatrixDLHook + per-PRB and NrSaCsiSnrRowHook shifts):
 *   Path A       carriers==2 : 64Q at 26, Phy.Thput at 28 → insert at 28, shift by 2.0f
 *   Path B       carriers>=4 : 64Q at 44, Phy.Thput at 46 (+1 if PDSCH on) → insert at 46/47, shift by 4.0f
 *   Path C inline carriers==3 : 64Q label at 46 h=2.0, bar at 46.3 h=1.4
 *                               → insert at 48 (+2 if PDSCH on), shift by 4.0f (2 rows × 2.0f)
 *
 * Property keys:
 *   PCell:
 *     16QAM DL : NR5G::Downlink_Measurements::PCell::NR_PCell_ModUsage_16QAM_DL  index=-1
 *     QPSK DL  : NR5G::Downlink_Measurements::PCell::NR_PCell_ModUsage_QPSK_DL   index=-1
 *   SCells (0-based SCell index in sysAFieldC):
 *     16QAM DL : NR5G::Downlink_Measurements::SCell::NR_SCell_ModUsage_16QAM_DL
 *     QPSK DL  : NR5G::Downlink_Measurements::SCell::NR_SCell_ModUsage_QPSK_DL
 *
 * Bar style: ch0 (same as 64Q Util. bars), deep blue via ch0.f(colorInt, 100.0f).
 */
public class NrSaModUsageRowHook {

    private static final String TAG = "NSGBandHook";

    private static final String KEY_16QAM_PCELL =
            "NR5G::Downlink_Measurements::PCell::NR_PCell_ModUsage_16QAM_DL";
    private static final String KEY_QPSK_PCELL =
            "NR5G::Downlink_Measurements::PCell::NR_PCell_ModUsage_QPSK_DL";
    private static final String KEY_16QAM_SCELL =
            "NR5G::Downlink_Measurements::SCell::NR_SCell_ModUsage_16QAM_DL";
    private static final String KEY_QPSK_SCELL =
            "NR5G::Downlink_Measurements::SCell::NR_SCell_ModUsage_QPSK_DL";

    private static final String ATTR_L8 = "k8";
    private static final String ATTR_M8 = "l8";

    // Shared ThreadLocal with NrSaCsiSnrRowHook — we read it, not own it.
    // Passed in via constructor from MainHook.
    private final ThreadLocal<Integer> carrierCountInO0;

    private final XposedInterface xposed;
    private final ClassLoader loader;

    // r31 builder methods
    private Method k2aRMethod; // M(float row, float h, float col, float w) → bh0 (label)
    private Method k2aSMethod; // N(float row, float h, float col, float w) → ch0 (bar)

    // bh0 label fields
    private Field veF;  // text
    private Field veG;  // align
    private Field veH;  // span

    // ch0 bar field + style method
    private Field   vfG;        // g: m8 data binding
    private Method  vfFMethod;  // void f(int color, float max)

    // l8 / m8 — property binding
    private Class<?> sysBClass;
    private Field    sysAFieldA; // key string
    private Field    sysAFieldB; // format string
    private Field    sysAFieldC; // index int

    // Unsafe for allocateInstance (m8 ctor stripped by R8)
    private Object unsafe;
    private Method unsafeAllocateInstance;

    // r31 list + xg0 row field
    private Field k2aListField;
    private Field vaRowField;

    // Deep blue color int (resolved from host app resources)
    private int deepBlueColor = 0;

    private boolean ready = false;

    public NrSaModUsageRowHook(XposedInterface xposed, ClassLoader loader,
                               ThreadLocal<Integer> carrierCountInO0) {
        this.xposed           = xposed;
        this.loader           = loader;
        this.carrierCountInO0 = carrierCountInO0;
        initReflection();
    }

    private void initReflection() {
        try {
            Class<?> k2aClass = Nsg.load(loader, Nsg.GRID_BUILDER);
            Class<?> veClass  = Nsg.load(loader, Nsg.GRID_LABEL);
            Class<?> vfClass  = Nsg.load(loader, Nsg.GRID_VALUE);

            k2aRMethod = k2aClass.getMethod("y", float.class, float.class, float.class, float.class);
            k2aSMethod = k2aClass.getMethod("z", float.class, float.class, float.class, float.class);

            veF = veClass.getField("f");
            veG = veClass.getField("g");
            veH = veClass.getField("h");

            vfG = vfClass.getDeclaredField("g");
            vfG.setAccessible(true);
            vfFMethod = vfClass.getMethod("f", int.class, float.class);

            sysBClass = Nsg.load(loader, ATTR_M8);
            Class<?> sysAClass = Nsg.load(loader, ATTR_L8);
            sysAFieldA = sysAClass.getDeclaredField("a");
            sysAFieldB = sysAClass.getDeclaredField("b");
            sysAFieldC = sysAClass.getDeclaredField("c");
            sysAFieldA.setAccessible(true);
            sysAFieldB.setAccessible(true);
            sysAFieldC.setAccessible(true);

            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            java.lang.reflect.Field unsafeField;
            try {
                unsafeField = unsafeClass.getDeclaredField("THE_ONE");
            } catch (NoSuchFieldException e2) {
                unsafeField = unsafeClass.getDeclaredField("theUnsafe");
            }
            unsafeField.setAccessible(true);
            unsafe = unsafeField.get(null);
            unsafeAllocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);

            k2aListField = k2aClass.getDeclaredField("c"); // j11.c: element list
            k2aListField.setAccessible(true);
            Class<?> vaClass = Nsg.load(loader, Nsg.GRID_ELEMENT);
            vaRowField = vaClass.getDeclaredField("b");
            vaRowField.setAccessible(true);

            // Resolve deep blue color from host app resources via ActivityThread
            try {
                Class<?> atClass = Class.forName("android.app.ActivityThread");
                Method   curApp  = atClass.getMethod("currentApplication");
                android.content.Context ctx = (android.content.Context) curApp.invoke(null);
                if (ctx != null) {
                    Resources res = ctx.getResources();
                    int colorId = res.getIdentifier("color_deep_blue", "color", ctx.getPackageName());
                    if (colorId != 0) {
                        deepBlueColor = ctx.getColor(colorId);
                    } else {
                        deepBlueColor = 0xFF1565C0;
                        Log.w(TAG, "NrSaModUsageRowHook: color_deep_blue not found, fallback");
                    }
                } else {
                    deepBlueColor = 0xFF1565C0;
                }
            } catch (Exception ce) {
                deepBlueColor = 0xFF1565C0;
                Log.w(TAG, "NrSaModUsageRowHook: color lookup failed: " + ce);
            }

            ready = true;
        } catch (Exception e) {
            Log.e(TAG, "NrSaModUsageRowHook: initReflection failed: " + e);
        }
    }

    public void install() {
        if (!ready) {
            Log.w(TAG, "NrSaModUsageRowHook: skipping install — reflection not ready");
            return;
        }
        installGridPageHook();
        Log.i(TAG, "NrSaModUsageRowHook: installed");
    }

    // -----------------------------------------------------------------------
    // Hook: static yg0.g0(r31) — inject when called from db0.k0()
    // -----------------------------------------------------------------------

    private void installGridPageHook() {
        try {
            Class<?> v6bClass = Nsg.load(loader, Nsg.GRID_PAGE);
            Class<?> k2aClass = Nsg.load(loader, Nsg.GRID_BUILDER);
            Method   k0Method = v6bClass.getDeclaredMethod("g0", k2aClass); // yg0.g0(r31)

            xposed.hook(k0Method).intercept(new Hooker() {
                @Override
                public Object intercept(@NonNull XposedInterface.Chain chain) throws Throwable {
                    Object  k2aArg   = chain.getArg(0);
                    Integer carriers = carrierCountInO0.get();
                    boolean inO0     = carriers != null;
                    if (inO0 && k2aArg != null) {
                        injectModUsageRows(k2aArg, carriers);
                    }
                    return chain.proceed();
                }
            });
        } catch (Exception e) {
            Log.e(TAG, "NrSaModUsageRowHook: yg0.g0 hook failed: " + e);
        }
    }

    // -----------------------------------------------------------------------
    // Injection: insert 16QAM and QPSK rows after 64Q Util., before Phy. Thput
    // -----------------------------------------------------------------------

    private void injectModUsageRows(Object k2aObj, int carriers) {
        try {
            // Per-path geometry — matches db0.k0() exactly
            //   Path A  carriers==2 : 64Q at row 23, label h=1.0, bar h=1.0, no offset
            //   Path B  carriers>=4 : 64Q at row 38, label h=1.0, bar h=1.0, no offset
            //   Path C  carriers==3 : 64Q at row 38, label h=2.0, bar h=1.4, offset +0.3f
            boolean isInline3 = (carriers == 3);
            boolean isPathA   = (carriers == 2);

            // insertRow = Phy.Thput row AFTER SACAMatrixDLHook and NrSaCsiSnrRowHook have already shifted things.
            //
            // Original (pre-hook) Phy.Thput positions:
            //   Path A carriers==2 : 24  — RSRP +2.0, per-PRB +1.0, CSI SNR +1.0  → 28
            //   Path B carriers>=4 : 40  — RSRP +3.0, per-PRB +2.0, CSI SNR +1.0  → 46
            //   Path C carriers==3 : 40  — RSRP +4.0, per-PRB +2.0, CSI SNR +2.0  → 48
            // When PDSCH SINR toggle is on, NrSaCsiSnrRowHook adds another +labelHeight shift.
            boolean pdschEnabled = SettingsToggleHook.nrPdschSnrEnabled();
            float pdschShift = pdschEnabled ? 1.0f : 0.0f;  // CSI SNR labelHeight is 1.0 for carriers!=3, 2.0 for carriers==3
            float insertRow;
            if (isPathA) {
                insertRow = 28.0f + pdschShift;  // 24 + 2 (RSRP) + 1 (per-PRB) + 1 (CSI SNR) + PDSCH
            } else if (isInline3) {
                insertRow = 48.0f + (pdschEnabled ? 2.0f : 0.0f);  // 40 + 4 (RSRP) + 2 (per-PRB) + 2 (CSI SNR) + PDSCH
            } else {
                insertRow = 46.0f + pdschShift;  // 40 + 3 (RSRP) + 2 (per-PRB) + 1 (CSI SNR) + PDSCH
            }
            // For carriers>=4, SCell bars span 2 sub-rows (row1 and row1+1.0), so
            // labelHeight must be 2.0 to prevent QPSK from overlapping 16QAM's 2nd sub-row.
            float labelHeight = (isInline3 || carriers >= 4) ? 2.0f : 1.0f;
            float barHeight   = isInline3 ? 1.4f : 1.0f;
            float barOffset   = isInline3 ? 0.3f : 0.0f;

            // Two new rows inserted at insertRow (16QAM) and insertRow+labelHeight (QPSK)
            float row1 = insertRow;                // 16QAM
            float row2 = insertRow + labelHeight;  // QPSK
            float shiftAmount = 2 * labelHeight;   // make room for both rows

            // Shift all existing elements at row >= row1 down by shiftAmount
            java.util.ArrayList<?> list = (java.util.ArrayList<?>) k2aListField.get(k2aObj);
            if (list != null) {
                for (Object elem : list) {
                    float elemRow = (float) vaRowField.get(elem);
                    if (elemRow >= row1) {
                        vaRowField.set(elem, elemRow + shiftAmount);
                    }
                }
            }

            // --- 16QAM label ---
            Object label16 = k2aRMethod.invoke(k2aObj, row1, labelHeight, 0.0f, 27.0f);
            if (label16 != null) {
                veF.set(label16, "16Q Util.");
                Nsg.setInt(veG, label16, 0);
                Nsg.setInt(veH, label16, 1);
            }

            // --- 16QAM PCell bar (unchanged) ---
            injectModUsageBar(k2aObj, row1 + barOffset, barHeight, 30.0f,
                    KEY_16QAM_PCELL, -1);

            // --- 16QAM SCell bars (mirror SACAMatrixDLHook SCell geometry) ---
            if (isPathA) {
                // 1 SCell: col 65, same row
                injectModUsageBar(k2aObj, row1, barHeight, 65.0f,
                        KEY_16QAM_SCELL, 0);
            } else if (isInline3) {
                // 2 SCells: stacked in col 65, each h=1.0
                injectModUsageBar(k2aObj, row1, 1.0f, 65.0f,
                        KEY_16QAM_SCELL, 0);
                injectModUsageBar(k2aObj, row1 + 1.0f, 1.0f, 65.0f,
                        KEY_16QAM_SCELL, 1);
            } else {
                // 3 SCells: SCell0 under PCell in col 30; SCell1/2 in col 65
                injectModUsageBar(k2aObj, row1 + 1.0f, 1.0f, 30.0f,
                        KEY_16QAM_SCELL, 0);
                injectModUsageBar(k2aObj, row1, 1.0f, 65.0f,
                        KEY_16QAM_SCELL, 1);
                injectModUsageBar(k2aObj, row1 + 1.0f, 1.0f, 65.0f,
                        KEY_16QAM_SCELL, 2);
            }

            // --- QPSK label ---
            Object labelQpsk = k2aRMethod.invoke(k2aObj, row2, labelHeight, 0.0f, 27.0f);
            if (labelQpsk != null) {
                veF.set(labelQpsk, "QPSK Util.");
                Nsg.setInt(veG, labelQpsk, 0);
                Nsg.setInt(veH, labelQpsk, 1);
            }

            // --- QPSK PCell bar (unchanged) ---
            injectModUsageBar(k2aObj, row2 + barOffset, barHeight, 30.0f,
                    KEY_QPSK_PCELL, -1);

            // --- QPSK SCell bars (mirror SACAMatrixDLHook SCell geometry) ---
            if (isPathA) {
                injectModUsageBar(k2aObj, row2, barHeight, 65.0f,
                        KEY_QPSK_SCELL, 0);
            } else if (isInline3) {
                injectModUsageBar(k2aObj, row2, 1.0f, 65.0f,
                        KEY_QPSK_SCELL, 0);
                injectModUsageBar(k2aObj, row2 + 1.0f, 1.0f, 65.0f,
                        KEY_QPSK_SCELL, 1);
            } else {
                injectModUsageBar(k2aObj, row2 + 1.0f, 1.0f, 30.0f,
                        KEY_QPSK_SCELL, 0);
                injectModUsageBar(k2aObj, row2, 1.0f, 65.0f,
                        KEY_QPSK_SCELL, 1);
                injectModUsageBar(k2aObj, row2 + 1.0f, 1.0f, 65.0f,
                        KEY_QPSK_SCELL, 2);
            }

        } catch (Exception e) {
            Log.w(TAG, "NrSaModUsageRowHook: injectModUsageRows failed: " + e);
        }
    }

    /**
     * Creates a single ch0 bar bound to the given property key/index.
     * All ModUsage bars share the same deep-blue color and 100.0f max scale.
     */
    private void injectModUsageBar(Object k2aObj, float row, float height, float col,
                                   String key, int index) throws Exception {
        Object bar = k2aSMethod.invoke(k2aObj, row, height, col, 34.0f);
        if (bar != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, key);
            sysAFieldB.set(prop, "%.1f %%");
            sysAFieldC.set(prop, index);
            vfG.set(bar, prop);
            vfFMethod.invoke(bar, deepBlueColor, 100.0f);
        }
    }
}
