package com.nsgmod.band;

import android.util.Log;

import androidx.annotation.NonNull;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface.Hooker;

/**
 * Adds "SS-RSRP" and "CSI-RSRP" rows immediately after the "ARFCN/PCI" row on the
 * NR-SA CA Matrix DL page (db0).
 *
 * v4.8.17 targets: r31 (grid builder; b = element list; M = add label bh0, N = add bar ch0,
 * O = add value cell dh0), xg0 (element base; b = row, d = column), bh0 (label: f text, g align,
 * h span), ch0 (bar: g = m8 binding), dh0 (value cell: g(m8,boolean) = set binding,
 * j(int,int) = set color), l8/m8 (attribute binding: a key, b format, c index).
 *
 * This hook is installed BEFORE NrSaCsiSnrRowHook so it runs outermost (first) in the
 * yg0.g0(r31) chain. NrSaCsiSnrRowHook and NrSaModUsageRowHook have already been updated
 * to use insertion rows that account for the shift introduced here.
 *
 * Row geometry per carrier path:
 *
 *   Path A  carriers==2 (1 SCell)  — single-height rows (h=1.0, barOffset=0, barH=1.0)
 *     ARFCN/PCI at row 9.  Insert SS-RSRP at 10, CSI-RSRP at 11. Shift ≥10 by +2.0.
 *     Columns: PCell col=30 w=34, SCell[0] col=65 w=34.
 *
 *   Path B  carriers==3 (2 SCells, inline)  — double-height rows (h=2.0, barOffset=+0.3, barH=1.4)
 *     ARFCN/PCI at row 10 (h=2). Insert SS-RSRP at 12, CSI-RSRP at 14. Shift ≥12 by +4.0.
 *     SS-RSRP:  PCell bar at row 12.3 h=1.4 col=30; SCell[0] bar at row 12.0 h=1.0 col=65;
 *               SCell[1] bar at row 13.0 h=1.0 col=65.
 *     CSI-RSRP: PCell bar at row 14.3 h=1.4 col=30 only.
 *
 *   Path C  carriers>=4 (3 SCells)  — single-height rows (h=1.0, barOffset=0, barH=1.0)
 *     ARFCN/PCI at row 10 (sub-rows 10+11). Insert SS-RSRP at 12, CSI-RSRP at 14. Shift ≥12 by +3.0.
 *     SS-RSRP:  PCell col=30 row=12; SCell[0] col=30 row=13; SCell[1] col=65 row=12; SCell[2] col=65 row=13.
 *     CSI-RSRP: PCell col=30 row=14 only (same style as CSI SNR / ModUsage).
 *
 * Property keys:
 *   PCell SS-RSRP  : NR5G::Downlink_Measurements::NR_SS_RSRP       index=-1  format="%.1f dBm"
 *   SCell SS-RSRP  : NR5G::Cell_Measurements::NR_Cells_RSRP         index=N   format="%.1f dBm"
 *   CSI-RSRP PCell : NR5G::Downlink_Measurements::NR_CSI_RSRP       index=-1  format="%.1f dBm"
 *
 * Also adds a "TP/PRB" text row (Physical Throughput per PRB, DL) between the
 * RBs row and the CQI row. PCell uses default color; SCells use holo_purple.
 * The per-PRB shift is applied after the RSRP shift, before NrSaCsiSnrRowHook runs.
 *   Path A: shift ≥18 by +1.0  (RBs at 17, TP/PRB at 18, CQI at 19)
 *   Path B: shift ≥28 by +2.0  (RBs at 26, TP/PRB at 28, CQI at 30)
 *   Path C: shift ≥27 by +2.0  (RBs at 25-26, TP/PRB at 27-28, CQI at 29-30)
 *
 * Also appends SSB Beam Index to the existing ARFCN/PCI row cells and renames
 * the label to "ARFCN/PCI/Beam". No row shift needed — the ARFCN/PCI row is at
 * row 9 (Path A) or 10 (Path B/C), below all shift thresholds.
 *   PCell: NR5G::Serving_Cell::NR_SSB_Beam_Index (index=-1)
 *   SCells: NR5G::Cell_Measurements::NR_Cells_BeamIndex (index=1/2/3, 1-based)
 */
public class SACAMatrixDLHook {

    private static final String TAG = "NSGBandHook";

    private static final String ATTR_L8 = "k8";
    private static final String ATTR_M8 = "l8";

    // Shared ThreadLocal owned by NrSaCsiSnrRowHook — read-only here.
    private final ThreadLocal<Integer> carrierCountInO0;

    private final XposedInterface xposed;
    private final ClassLoader loader;

    // r31 builder methods
    private Method k2aRMethod; // M(float row, float h, float col, float w) → bh0 (label)
    private Method k2aSMethod; // N(float row, float h, float col, float w) → ch0 (bar)
    private Method k2aTMethod; // O(float row, float h, float col, float w) → dh0 (text cell)

    // bh0 label fields
    private Field veF; // text
    private Field veG; // align
    private Field veH; // span
    private Class<?> veClass; // bh0 for isInstance checks

    // ch0 bar data-binding field
    private Field vfBinding; // g — m8 data binding

    // dh0 value cell methods
    private Method v6gGMethod; // g(m8, boolean) → data binding (PCell, index set manually)
    private Method v6gJMethod; // j(int appearance, int color) → text coloring (SCell)
    private Class<?> vgClass; // dh0 for isInstance checks

    // l8 / m8 — property binding
    private Class<?> sysBClass;
    private Field sysAFieldA; // final String key
    private Field sysAFieldB; // final String format
    private Field sysAFieldC; // int index

    // Unsafe for allocateInstance (m8 ctor stripped by R8)
    private Object unsafe;
    private Method unsafeAllocateInstance;

    // r31 list + xg0 row/col fields
    private Field k2aListField;
    private Field vaRowField;
    private Field vaColField; // xg0.d (col)

    private boolean ready = false;

    public SACAMatrixDLHook(XposedInterface xposed, ClassLoader loader,
                           ThreadLocal<Integer> carrierCountInO0) {
        this.xposed = xposed;
        this.loader = loader;
        this.carrierCountInO0 = carrierCountInO0;
        initReflection();
    }

    private void initReflection() {
        try {
            Class<?> k2aClass = Nsg.load(loader, Nsg.GRID_BUILDER);
            veClass  = Nsg.load(loader, Nsg.GRID_LABEL);
            Class<?> vfClass  = Nsg.load(loader, Nsg.GRID_VALUE);

            k2aRMethod = k2aClass.getMethod("y", float.class, float.class, float.class, float.class);
            k2aSMethod = k2aClass.getMethod("z", float.class, float.class, float.class, float.class);
            k2aTMethod = k2aClass.getMethod("A", float.class, float.class, float.class, float.class);

            veF = veClass.getField("f");
            veG = veClass.getField("g");
            veH = veClass.getField("h");

            vfBinding = vfClass.getDeclaredField("g");
            vfBinding.setAccessible(true);

            sysBClass = Nsg.load(loader, ATTR_M8);
            Class<?> sysAClass = Nsg.load(loader, ATTR_L8);
            sysAFieldA = sysAClass.getDeclaredField("a");
            sysAFieldB = sysAClass.getDeclaredField("b");
            sysAFieldC = sysAClass.getDeclaredField("c");
            sysAFieldA.setAccessible(true);
            sysAFieldB.setAccessible(true);
            sysAFieldC.setAccessible(true);

            vgClass = Nsg.load(loader, Nsg.GRID_MULTI);
            v6gGMethod = vgClass.getMethod("g", sysBClass, boolean.class);
            v6gJMethod = vgClass.getMethod("j", int.class, int.class);

            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            java.lang.reflect.Field unsafeField;
            try {
                unsafeField = unsafeClass.getDeclaredField("THE_ONE"); // Android/Dalvik
            } catch (NoSuchFieldException e2) {
                unsafeField = unsafeClass.getDeclaredField("theUnsafe"); // OpenJDK fallback
            }
            unsafeField.setAccessible(true);
            unsafe = unsafeField.get(null);
            unsafeAllocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);

            k2aListField = k2aClass.getDeclaredField("c"); // j11.c: element list
            k2aListField.setAccessible(true);
            Class<?> vaClass = Nsg.load(loader, Nsg.GRID_ELEMENT);
            vaRowField = vaClass.getDeclaredField("b");
            vaRowField.setAccessible(true);
            vaColField = vaClass.getDeclaredField("d");
            vaColField.setAccessible(true);

            ready = true;
        } catch (Exception e) {
            Log.e(TAG, "SACAMatrixDLHook: initReflection failed: " + e);
        }
    }

    public void install() {
        if (!ready) {
            Log.w(TAG, "SACAMatrixDLHook: skipping install — reflection not ready");
            return;
        }
        installGridPageHook();
        Log.i(TAG, "SACAMatrixDLHook: installed");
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
                        injectRsrpRows(k2aArg, carriers);
                    }
                    return chain.proceed();
                }
            });
        } catch (Exception e) {
            Log.e(TAG, "SACAMatrixDLHook: yg0.g0 hook failed: " + e);
        }
    }

    // -----------------------------------------------------------------------
    // Injection: insert SS-RSRP and CSI-RSRP rows after ARFCN/PCI row
    // -----------------------------------------------------------------------

    private void injectRsrpRows(Object k2aObj, int carriers) {
        try {
            // Determine path geometry
            boolean isPathA   = (carriers == 2);  // 1 SCell, single-height
            boolean isInline3 = (carriers == 3);  // 2 SCells, double-height inline
            // carriers >= 4: 3 SCells, single-height h0() path

            // SS-RSRP and CSI-RSRP both insert right after ARFCN/PCI.
            // Path A: ARFCN/PCI at row 9 → insert SS-RSRP at 10, CSI-RSRP at 11
            //         Each logical row has height 1.0 → total shift = 2.0
            // Path B: ARFCN/PCI at row 10 (h=2) → insert SS-RSRP at 12, CSI-RSRP at 14
            //         Each logical row has height 2.0 → total shift = 4.0
            // Path C: ARFCN/PCI at row 10 (sub-rows 10+11) → insert SS-RSRP at 12, CSI-RSRP at 14
            //         Each logical row spans 2 sub-rows at height 1.0 → total shift = 4.0
            float ssRsrpRow;   // row of SS-RSRP label / first bar
            float csiRsrpRow;  // row of CSI-RSRP label / bar
            float shiftFrom;   // shift all elements at row >= shiftFrom
            float shiftAmount; // how much to shift

            if (isPathA) {
                ssRsrpRow   = 10.0f;
                csiRsrpRow  = 11.0f;
                shiftFrom   = 10.0f;
                shiftAmount = 2.0f;
            } else if (isInline3) {
                // Path B: double-height rows, each logical row h=2.0 → 2 rows × 2.0 = 4.0
                ssRsrpRow   = 12.0f;
                csiRsrpRow  = 14.0f;
                shiftFrom   = 12.0f;
                shiftAmount = 4.0f;
            } else {
                // Path C: SS-RSRP 2 sub-rows + CSI-RSRP 1 sub-row = 3.0
                ssRsrpRow   = 12.0f;
                csiRsrpRow  = 14.0f;
                shiftFrom   = 12.0f;
                shiftAmount = 3.0f;
            }

            // Shift all existing elements that fall at or after the insertion point
            java.util.ArrayList<?> list = (java.util.ArrayList<?>) k2aListField.get(k2aObj);
            if (list != null) {
                for (Object elem : list) {
                    float elemRow = (float) vaRowField.get(elem);
                    if (elemRow >= shiftFrom) {
                        vaRowField.set(elem, elemRow + shiftAmount);
                    }
                }
            }

            if (isPathA) {
                injectRsrpRowsPathA(k2aObj, ssRsrpRow, csiRsrpRow);
            } else if (isInline3) {
                injectRsrpRowsPathB(k2aObj, ssRsrpRow, csiRsrpRow);
            } else {
                injectRsrpRowsPathC(k2aObj, ssRsrpRow, csiRsrpRow);
            }

            float perPrbShiftFrom;
            float perPrbShiftAmount;
            float perPrbInsertRow;

            if (isPathA) {
                perPrbShiftFrom   = 18.0f;
                perPrbShiftAmount = 1.0f;
                perPrbInsertRow   = 18.0f;
            } else if (isInline3) {
                perPrbShiftFrom   = 28.0f;
                perPrbShiftAmount = 2.0f;
                perPrbInsertRow   = 28.0f;
            } else {
                perPrbShiftFrom   = 27.0f;
                perPrbShiftAmount = 2.0f;
                perPrbInsertRow   = 27.0f;
            }

            java.util.ArrayList<?> list2 = (java.util.ArrayList<?>) k2aListField.get(k2aObj);
            if (list2 != null) {
                for (Object elem : list2) {
                    float elemRow = (float) vaRowField.get(elem);
                    if (elemRow >= perPrbShiftFrom) {
                        vaRowField.set(elem, elemRow + perPrbShiftAmount);
                    }
                }
            }

            if (isPathA) {
                injectPerPrbRowsPathA(k2aObj, perPrbInsertRow);
            } else if (isInline3) {
                injectPerPrbRowsPathB(k2aObj, perPrbInsertRow);
            } else {
                injectPerPrbRowsPathC(k2aObj, perPrbInsertRow);
            }

            float arfcnRow;
            if (isPathA) {
                arfcnRow = 9.0f;
            } else {
                arfcnRow = 10.0f;
            }

            java.util.ArrayList<?> beamList = (java.util.ArrayList<?>) k2aListField.get(k2aObj);
            if (beamList != null) {
                for (Object elem : beamList) {
                    try {
                        float elemRow = (float) vaRowField.get(elem);
                        float elemCol = (float) vaColField.get(elem);
                        if (vgClass.isInstance(elem) && (elemRow == arfcnRow || elemRow == arfcnRow + 1.0f)) {
                            if (elemCol == 30.0f) {
                                Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
                                if (elemRow == arfcnRow) {
                                    sysAFieldA.set(prop, "NR5G::Serving_Cell::NR_SSB_Beam_Index");
                                    sysAFieldB.set(prop, "%d");
                                    sysAFieldC.set(prop, -1);
                                } else {
                                    sysAFieldA.set(prop, "NR5G::Cell_Measurements::NR_Cells_BeamIndex");
                                    sysAFieldB.set(prop, "%d");
                                    sysAFieldC.set(prop, 1);
                                }
                                v6gGMethod.invoke(elem, prop, false);
                            } else if (elemCol == 65.0f) {
                                int scellIdx;
                                if (isPathA) {
                                    scellIdx = 0;
                                } else if (isInline3) {
                                    scellIdx = (int) (elemRow - arfcnRow);
                                } else {
                                    scellIdx = (int) (elemRow - arfcnRow) + 1;
                                }
                                Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
                                sysAFieldA.set(prop, "NR5G::Cell_Measurements::NR_Cells_BeamIndex");
                                sysAFieldB.set(prop, "%d");
                                sysAFieldC.set(prop, scellIdx + 1);
                                v6gGMethod.invoke(elem, prop, false);
                            }
                        } else if (elemRow == arfcnRow && veClass.isInstance(elem) && elemCol == 0.0f) {
                            veF.set(elem, "ARFCN/PCI/Beam");
                        }
                    } catch (Exception ce) {
                        Log.w(TAG, "SACAMatrixDLHook: beam inject failed: " + ce);
                    }
                }
            }

        } catch (Exception e) {
            Log.w(TAG, "SACAMatrixDLHook: injectRsrpRows failed: " + e);
        }
    }

    /**
     * Path A: carriers==2 (1 SCell), single-height rows (h=1.0, barOffset=0, barH=1.0).
     *
     * SS-RSRP row at ssRsrpRow:
     *   label col=0 w=27
     *   PCell bar col=30 w=34  key=NR_SS_RSRP index=-1
     *   SCell[0] bar col=65 w=34  key=NR_Cells_RSRP index=1
     *
     * CSI-RSRP row at csiRsrpRow:
     *   label col=0 w=27
     *   PCell bar col=30 w=34  key=NR_CSI_RSRP index=-1
     */
    private void injectRsrpRowsPathA(Object k2aObj, float ssRsrpRow, float csiRsrpRow)
            throws Exception {
        final float h = 1.0f;

        // SS-RSRP label
        Object ssLabel = k2aRMethod.invoke(k2aObj, ssRsrpRow, h, 0.0f, 27.0f);
        if (ssLabel != null) {
            veF.set(ssLabel, "SS-RSRP");
            Nsg.setInt(veG, ssLabel, 0);
            Nsg.setInt(veH, ssLabel, 1);
        }

        // SS-RSRP PCell bar
        Object ssPCellBar = k2aSMethod.invoke(k2aObj, ssRsrpRow, h, 30.0f, 34.0f);
        if (ssPCellBar != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Downlink_Measurements::NR_SS_RSRP");
            sysAFieldB.set(prop, "%.1f dBm");
            sysAFieldC.set(prop, -1);
            vfBinding.set(ssPCellBar, prop);
        }

        // SS-RSRP SCell[0] bar
        Object ssSCell0Bar = k2aSMethod.invoke(k2aObj, ssRsrpRow, h, 65.0f, 34.0f);
        if (ssSCell0Bar != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Cell_Measurements::NR_Cells_RSRP");
            sysAFieldB.set(prop, "%.1f dBm");
            sysAFieldC.set(prop, 1);
            vfBinding.set(ssSCell0Bar, prop);
        }

        // CSI-RSRP label
        Object csiLabel = k2aRMethod.invoke(k2aObj, csiRsrpRow, h, 0.0f, 27.0f);
        if (csiLabel != null) {
            veF.set(csiLabel, "CSI-RSRP");
            Nsg.setInt(veG, csiLabel, 0);
            Nsg.setInt(veH, csiLabel, 1);
        }

        // CSI-RSRP PCell bar (PCell only)
        Object csiPCellBar = k2aSMethod.invoke(k2aObj, csiRsrpRow, h, 30.0f, 34.0f);
        if (csiPCellBar != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Downlink_Measurements::NR_CSI_RSRP");
            sysAFieldB.set(prop, "%.1f dBm");
            sysAFieldC.set(prop, -1);
            vfBinding.set(csiPCellBar, prop);
        }
    }

    /**
     * Path B: carriers==3 (2 SCells), double-height rows (h=2.0, PCell barOffset=+0.3, barH=1.4).
     * SCell bars use h=1.0, no offset; they stack at row and row+1 within col=65.
     *
     * SS-RSRP at ssRsrpRow (=12.0):
     *   label row=12.0 h=2.0 col=0 w=27
     *   PCell bar row=12.3 h=1.4 col=30 w=34  key=NR_SS_RSRP index=-1
     *   SCell[0] bar row=12.0 h=1.0 col=65 w=34  key=NR_Cells_RSRP index=1
     *   SCell[1] bar row=13.0 h=1.0 col=65 w=34  key=NR_Cells_RSRP index=2
     *
     * CSI-RSRP at csiRsrpRow (=14.0):
     *   label row=14.0 h=2.0 col=0 w=27
     *   PCell bar row=14.3 h=1.4 col=30 w=34  key=NR_CSI_RSRP index=-1
     */
    private void injectRsrpRowsPathB(Object k2aObj, float ssRsrpRow, float csiRsrpRow)
            throws Exception {
        final float labelH     = 2.0f;
        final float pcellBarH  = 1.4f;
        final float pcellOff   = 0.3f;
        final float scellBarH  = 1.0f;

        // SS-RSRP label
        Object ssLabel = k2aRMethod.invoke(k2aObj, ssRsrpRow, labelH, 0.0f, 27.0f);
        if (ssLabel != null) {
            veF.set(ssLabel, "SS-RSRP");
            Nsg.setInt(veG, ssLabel, 0);
            Nsg.setInt(veH, ssLabel, 1);
        }

        // SS-RSRP PCell bar
        Object ssPCellBar = k2aSMethod.invoke(k2aObj, ssRsrpRow + pcellOff, pcellBarH, 30.0f, 34.0f);
        if (ssPCellBar != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Downlink_Measurements::NR_SS_RSRP");
            sysAFieldB.set(prop, "%.1f dBm");
            sysAFieldC.set(prop, -1);
            vfBinding.set(ssPCellBar, prop);
        }

        // SS-RSRP SCell[0] bar — first sub-row in col=65
        Object ssSCell0Bar = k2aSMethod.invoke(k2aObj, ssRsrpRow, scellBarH, 65.0f, 34.0f);
        if (ssSCell0Bar != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Cell_Measurements::NR_Cells_RSRP");
            sysAFieldB.set(prop, "%.1f dBm");
            sysAFieldC.set(prop, 1);
            vfBinding.set(ssSCell0Bar, prop);
        }

        // SS-RSRP SCell[1] bar — second sub-row in col=65
        Object ssSCell1Bar = k2aSMethod.invoke(k2aObj, ssRsrpRow + 1.0f, scellBarH, 65.0f, 34.0f);
        if (ssSCell1Bar != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Cell_Measurements::NR_Cells_RSRP");
            sysAFieldB.set(prop, "%.1f dBm");
            sysAFieldC.set(prop, 2);
            vfBinding.set(ssSCell1Bar, prop);
        }

        // CSI-RSRP label
        Object csiLabel = k2aRMethod.invoke(k2aObj, csiRsrpRow, labelH, 0.0f, 27.0f);
        if (csiLabel != null) {
            veF.set(csiLabel, "CSI-RSRP");
            Nsg.setInt(veG, csiLabel, 0);
            Nsg.setInt(veH, csiLabel, 1);
        }

        // CSI-RSRP PCell bar (PCell only)
        Object csiPCellBar = k2aSMethod.invoke(k2aObj, csiRsrpRow + pcellOff, pcellBarH, 30.0f, 34.0f);
        if (csiPCellBar != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Downlink_Measurements::NR_CSI_RSRP");
            sysAFieldB.set(prop, "%.1f dBm");
            sysAFieldC.set(prop, -1);
            vfBinding.set(csiPCellBar, prop);
        }
    }

    /**
     * Path C: carriers>=4 (3 SCells), single-height rows (h=1.0, barOffset=0, barH=1.0).
     * Each logical row occupies 2 sub-rows: col=30 gets PCell+SCell[0], col=65 gets SCell[1]+SCell[2].
     * CSI-RSRP is PCell-only with same single-height style as CSI SNR / ModUsage.
     *
     * SS-RSRP at ssRsrpRow (=12.0):
     *   label row=12.0 h=1.0 col=0 w=27
     *   PCell bar  row=12.0 h=1.0 col=30 w=34  key=NR_SS_RSRP index=-1
     *   SCell[0] bar row=13.0 h=1.0 col=30 w=34  key=NR_Cells_RSRP index=1
     *   SCell[1] bar row=12.0 h=1.0 col=65 w=34  key=NR_Cells_RSRP index=2
     *   SCell[2] bar row=13.0 h=1.0 col=65 w=34  key=NR_Cells_RSRP index=3
     *
     * CSI-RSRP at csiRsrpRow (=14.0):
     *   label row=14.0 h=1.0 col=0 w=27
     *   PCell bar row=14.0 h=1.0 col=30 w=34  key=NR_CSI_RSRP index=-1
     */
    private void injectRsrpRowsPathC(Object k2aObj, float ssRsrpRow, float csiRsrpRow)
            throws Exception {
        final float h = 1.0f;

        // SS-RSRP label (at first sub-row)
        Object ssLabel = k2aRMethod.invoke(k2aObj, ssRsrpRow, h, 0.0f, 27.0f);
        if (ssLabel != null) {
            veF.set(ssLabel, "SS-RSRP");
            Nsg.setInt(veG, ssLabel, 0);
            Nsg.setInt(veH, ssLabel, 1);
        }

        // SS-RSRP PCell bar  — col=30 sub-row 0
        Object ssPCellBar = k2aSMethod.invoke(k2aObj, ssRsrpRow, h, 30.0f, 34.0f);
        if (ssPCellBar != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Downlink_Measurements::NR_SS_RSRP");
            sysAFieldB.set(prop, "%.1f dBm");
            sysAFieldC.set(prop, -1);
            vfBinding.set(ssPCellBar, prop);
        }

        // SS-RSRP SCell[0] bar — col=30 sub-row 1
        Object ssSCell0Bar = k2aSMethod.invoke(k2aObj, ssRsrpRow + 1.0f, h, 30.0f, 34.0f);
        if (ssSCell0Bar != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Cell_Measurements::NR_Cells_RSRP");
            sysAFieldB.set(prop, "%.1f dBm");
            sysAFieldC.set(prop, 1);
            vfBinding.set(ssSCell0Bar, prop);
        }

        // SS-RSRP SCell[1] bar — col=65 sub-row 0
        Object ssSCell1Bar = k2aSMethod.invoke(k2aObj, ssRsrpRow, h, 65.0f, 34.0f);
        if (ssSCell1Bar != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Cell_Measurements::NR_Cells_RSRP");
            sysAFieldB.set(prop, "%.1f dBm");
            sysAFieldC.set(prop, 2);
            vfBinding.set(ssSCell1Bar, prop);
        }

        // SS-RSRP SCell[2] bar — col=65 sub-row 1
        Object ssSCell2Bar = k2aSMethod.invoke(k2aObj, ssRsrpRow + 1.0f, h, 65.0f, 34.0f);
        if (ssSCell2Bar != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Cell_Measurements::NR_Cells_RSRP");
            sysAFieldB.set(prop, "%.1f dBm");
            sysAFieldC.set(prop, 3);
            vfBinding.set(ssSCell2Bar, prop);
        }

        // CSI-RSRP label — single-height, same style as CSI SNR / ModUsage
        Object csiLabel = k2aRMethod.invoke(k2aObj, csiRsrpRow, h, 0.0f, 27.0f);
        if (csiLabel != null) {
            veF.set(csiLabel, "CSI-RSRP");
            Nsg.setInt(veG, csiLabel, 0);
            Nsg.setInt(veH, csiLabel, 1);
        }

        // CSI-RSRP PCell bar (PCell only)
        Object csiPCellBar = k2aSMethod.invoke(k2aObj, csiRsrpRow, h, 30.0f, 34.0f);
        if (csiPCellBar != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Downlink_Measurements::NR_CSI_RSRP");
            sysAFieldB.set(prop, "%.1f dBm");
            sysAFieldC.set(prop, -1);
            vfBinding.set(csiPCellBar, prop);
        }
    }

    /**
     * Path A: carriers==2 (1 SCell), single-height rows (h=1.0).
     * TP/PRB row at insertRow:
     *   label col=0 w=27 h=1.0
     *   PCell text col=30 w=34 h=1.0  key=NR_PCell_Physical_Throughput_per_PRB_DL index=-1
     *   SCell[0] text col=65 w=34 h=1.0  key=NR_SCell_Physical_Throughput_per_PRB_DL index=0
     */
    private void injectPerPrbRowsPathA(Object k2aObj, float insertRow)
            throws Exception {
        final float h = 1.0f;

        Object label = k2aRMethod.invoke(k2aObj, insertRow, h, 0.0f, 27.0f);
        if (label != null) {
            veF.set(label, "TP/PRB");
            Nsg.setInt(veG, label, 0);
            Nsg.setInt(veH, label, 1);
        }

        Object pcellText = k2aTMethod.invoke(k2aObj, insertRow, h, 30.0f, 34.0f);
        if (pcellText != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Downlink_Measurements::PCell::NR_PCell_Physical_Throughput_per_PRB_DL");
            sysAFieldB.set(prop, "%.1f Bits");
            sysAFieldC.set(prop, -1);
            v6gGMethod.invoke(pcellText, prop, false);
        }

        Object scellText = k2aTMethod.invoke(k2aObj, insertRow, h, 65.0f, 34.0f);
        if (scellText != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Downlink_Measurements::SCell::NR_SCell_Physical_Throughput_per_PRB_DL");
            sysAFieldB.set(prop, "%.1f Bits");
            sysAFieldC.set(prop, 0);
            v6gGMethod.invoke(scellText, prop, false);
            v6gJMethod.invoke(scellText, 0, 0xFFAA66CC);
        }
    }

    /**
     * Path B: carriers==3 (2 SCells), double-height rows (label h=2.0, PCell text h=2.0, SCell text h=1.0).
     * TP/PRB row at insertRow:
     *   label col=0 w=27 h=2.0
     *   PCell text col=30 w=34 h=2.0  key=NR_PCell_Physical_Throughput_per_PRB_DL index=-1
     *   SCell[0] text col=65 w=34 h=1.0  key=NR_SCell_Physical_Throughput_per_PRB_DL index=0
     *   SCell[1] text col=65 w=34 h=1.0 row=insertRow+1  key=NR_SCell_Physical_Throughput_per_PRB_DL index=1
     */
    private void injectPerPrbRowsPathB(Object k2aObj, float insertRow)
            throws Exception {
        final float labelH = 2.0f;
        final float pcellH  = 2.0f;
        final float scellH  = 1.0f;

        Object label = k2aRMethod.invoke(k2aObj, insertRow, labelH, 0.0f, 27.0f);
        if (label != null) {
            veF.set(label, "TP/PRB");
            Nsg.setInt(veG, label, 0);
            Nsg.setInt(veH, label, 1);
        }

        Object pcellText = k2aTMethod.invoke(k2aObj, insertRow, pcellH, 30.0f, 34.0f);
        if (pcellText != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Downlink_Measurements::PCell::NR_PCell_Physical_Throughput_per_PRB_DL");
            sysAFieldB.set(prop, "%.1f Bits");
            sysAFieldC.set(prop, -1);
            v6gGMethod.invoke(pcellText, prop, false);
        }

        Object scell0Text = k2aTMethod.invoke(k2aObj, insertRow, scellH, 65.0f, 34.0f);
        if (scell0Text != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Downlink_Measurements::SCell::NR_SCell_Physical_Throughput_per_PRB_DL");
            sysAFieldB.set(prop, "%.1f Bits");
            sysAFieldC.set(prop, 0);
            v6gGMethod.invoke(scell0Text, prop, false);
            v6gJMethod.invoke(scell0Text, 0, 0xFFAA66CC);
        }

        Object scell1Text = k2aTMethod.invoke(k2aObj, insertRow + 1.0f, scellH, 65.0f, 34.0f);
        if (scell1Text != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Downlink_Measurements::SCell::NR_SCell_Physical_Throughput_per_PRB_DL");
            sysAFieldB.set(prop, "%.1f Bits");
            sysAFieldC.set(prop, 1);
            v6gGMethod.invoke(scell1Text, prop, false);
            v6gJMethod.invoke(scell1Text, 0, 0xFFAA66CC);
        }
    }

    /**
     * Path C: carriers>=4 (3 SCells), single-height rows (h=1.0, 2 sub-rows per logical row).
     * col=30 gets PCell (sub-row 0) + SCell[0] (sub-row 1); col=65 gets SCell[1] (sub-row 0) + SCell[2] (sub-row 1).
     * TP/PRB row at insertRow:
     *   label col=0 w=27 h=1.0
     *   PCell text col=30 w=34 h=1.0 row=insertRow      key=NR_PCell_Physical_Throughput_per_PRB_DL index=-1
     *   SCell[0] text col=30 w=34 h=1.0 row=insertRow+1  key=NR_SCell_Physical_Throughput_per_PRB_DL index=0
     *   SCell[1] text col=65 w=34 h=1.0 row=insertRow    key=NR_SCell_Physical_Throughput_per_PRB_DL index=1
     *   SCell[2] text col=65 w=34 h=1.0 row=insertRow+1  key=NR_SCell_Physical_Throughput_per_PRB_DL index=2
     */
    private void injectPerPrbRowsPathC(Object k2aObj, float insertRow)
            throws Exception {
        final float h = 1.0f;

        Object label = k2aRMethod.invoke(k2aObj, insertRow, h, 0.0f, 27.0f);
        if (label != null) {
            veF.set(label, "TP/PRB");
            Nsg.setInt(veG, label, 0);
            Nsg.setInt(veH, label, 1);
        }

        Object pcellText = k2aTMethod.invoke(k2aObj, insertRow, h, 30.0f, 34.0f);
        if (pcellText != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Downlink_Measurements::PCell::NR_PCell_Physical_Throughput_per_PRB_DL");
            sysAFieldB.set(prop, "%.1f Bits");
            sysAFieldC.set(prop, -1);
            v6gGMethod.invoke(pcellText, prop, false);
        }

        Object scell0Text = k2aTMethod.invoke(k2aObj, insertRow + 1.0f, h, 30.0f, 34.0f);
        if (scell0Text != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Downlink_Measurements::SCell::NR_SCell_Physical_Throughput_per_PRB_DL");
            sysAFieldB.set(prop, "%.1f Bits");
            sysAFieldC.set(prop, 0);
            v6gGMethod.invoke(scell0Text, prop, false);
            v6gJMethod.invoke(scell0Text, 0, 0xFFAA66CC);
        }

        Object scell1Text = k2aTMethod.invoke(k2aObj, insertRow, h, 65.0f, 34.0f);
        if (scell1Text != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Downlink_Measurements::SCell::NR_SCell_Physical_Throughput_per_PRB_DL");
            sysAFieldB.set(prop, "%.1f Bits");
            sysAFieldC.set(prop, 1);
            v6gGMethod.invoke(scell1Text, prop, false);
            v6gJMethod.invoke(scell1Text, 0, 0xFFAA66CC);
        }

        Object scell2Text = k2aTMethod.invoke(k2aObj, insertRow + 1.0f, h, 65.0f, 34.0f);
        if (scell2Text != null) {
            Object prop = unsafeAllocateInstance.invoke(unsafe, sysBClass);
            sysAFieldA.set(prop, "NR5G::Downlink_Measurements::SCell::NR_SCell_Physical_Throughput_per_PRB_DL");
            sysAFieldB.set(prop, "%.1f Bits");
            sysAFieldC.set(prop, 2);
            v6gGMethod.invoke(scell2Text, prop, false);
            v6gJMethod.invoke(scell2Text, 0, 0xFFAA66CC);
        }
    }
}
