package com.nsgmod.band;

import android.util.Log;

import java.lang.reflect.Field;

/**
 * Symbol table for NSG qtrun v4.8.17 (package com.qtrun.QuickTest, R8 map-id 7c754059...).
 *
 * <p>This module targets exactly one NSG build. Every obfuscated name below was verified
 * against the decompiled v4.8.17 sources.
 * Names that only a single hook needs live as private constants inside that hook; this
 * class holds the ones shared by several hooks.
 *
 * <p>Naming: the constant describes the role of the class; the trailing comment
 * documents its members and purpose.
 */
public final class Nsg {

    private static final String TAG = "NSGBandHook";

    private Nsg() {
    }

    // -----------------------------------------------------------------------
    // Classes that keep their real names (not renamed by R8, used via JNI)
    // -----------------------------------------------------------------------
    public static final String WORKSPACE      = "com.qtrun.sys.Workspace";
    public static final String DATA_SOURCE    = "com.qtrun.sys.DataSource";
    public static final String PROPERTY       = "com.qtrun.sys.Property";
    public static final String PROPERTY_ITER  = "com.qtrun.sys.Property$Iterator";
    /** Attribute base class (fields: a=key String, b=format String, c=index int, d=Property). */
    public static final String SYS_ATTR_A     = "k8";
    /** Attribute subclass of k8 used for value bindings. */
    public static final String SYS_ATTR_B     = "l8";

    // -----------------------------------------------------------------------
    // Grid-page builder family (metric pages built from a row/col grid)
    // -----------------------------------------------------------------------
    /** Grid builder; y/z/A add label/bar/multi cells to list field c; field b holds the kf0 grid. */
    public static final String GRID_BUILDER   = "j11";
    /** Grid element base (row position field "b"). */
    public static final String GRID_ELEMENT   = "hf0";
    /** Abstract grid-page fragment base; static g0(builder) callback. */
    public static final String GRID_PAGE      = "if0";
    /** Grid container that owns the element list. */
    public static final String GRID_D         = "kf0";
    /** Label cell (text f, alignment g, span h). */
    public static final String GRID_LABEL     = "lf0";
    /** Value cell with one attribute (field g). */
    public static final String GRID_VALUE     = "mf0";
    /** Value cell with several attributes. */
    public static final String GRID_MULTI     = "nf0";

    // -----------------------------------------------------------------------
    // Page fragments (metric pages and cell tables)
    // -----------------------------------------------------------------------
    /** LTE "CAMatrixUL" page. */
    public static final String PAGE_LTE_CA_MATRIX_UL   = "yz";
    /** LTE "CAMatrix" (DL) page. */
    public static final String PAGE_LTE_CA_MATRIX_DL   = "zz";
    /** NR-NSA "LTE CA Matrix" page. */
    public static final String PAGE_NSA_LTE_CA_MATRIX  = "i90";
    /** NR-NSA "Dual Connectivity" page. */
    public static final String PAGE_NSA_DUAL_CONN      = "h90";
    /** NR-NSA "CA Matrix UL" page. */
    public static final String PAGE_NSA_CA_MATRIX_UL   = "a90";
    /** NR-SA "CA Matrix" (DL) page. */
    public static final String PAGE_SA_CA_MATRIX_DL    = "r90";
    /** NR-SA "CA Matrix UL" page. */
    public static final String PAGE_SA_CA_MATRIX_UL    = "s90";
    /** NR-SA "DedicatedMode" page. */
    public static final String PAGE_SA_DEDICATED_MODE  = "y90";

    // -----------------------------------------------------------------------
    // Shared helpers
    // -----------------------------------------------------------------------

    /**
     * Reads a numeric field regardless of whether NSG narrowed it to {@code byte},
     * {@code short} or kept it as {@code int}.
     */
    public static int getInt(Field f, Object target) throws IllegalAccessException {
        Class<?> t = f.getType();
        if (t == int.class) return f.getInt(target);
        if (t == byte.class) return f.getByte(target);
        if (t == short.class) return f.getShort(target);
        Object v = f.get(target);
        return v instanceof Number ? ((Number) v).intValue() : 0;
    }

    /** Writes a numeric field, narrowing to {@code byte}/{@code short} when needed. */
    public static void setInt(Field f, Object target, int value) throws IllegalAccessException {
        Class<?> t = f.getType();
        if (t == int.class) f.setInt(target, value);
        else if (t == byte.class) f.setByte(target, (byte) value);
        else if (t == short.class) f.setShort(target, (short) value);
        else f.set(target, value);
    }

    /**
     * Invokes a constructor, converting {@link Integer}/{@link Boolean} arguments to the
     * declared primitive parameter types (NSG uses {@code byte} for many small enums).
     */
    public static Object instantiate(java.lang.reflect.Constructor<?> ctor, Object... args)
            throws ReflectiveOperationException {
        return ctor.newInstance(coerce(args, ctor.getParameterTypes()));
    }

    private static Object[] coerce(Object[] args, Class<?>[] types) {
        Object[] out = args.clone();
        for (int i = 0; i < out.length && i < types.length; i++) {
            Object v = out[i];
            Class<?> t = types[i];
            if (v instanceof Number) {
                int n = ((Number) v).intValue();
                if (t == byte.class) out[i] = (byte) n;
                else if (t == short.class) out[i] = (short) n;
                else if (t == int.class) out[i] = n;
                else if (t == long.class) out[i] = ((Number) v).longValue();
                else if (t == float.class) out[i] = ((Number) v).floatValue();
                else if (t == double.class) out[i] = ((Number) v).doubleValue();
            }
        }
        return out;
    }

    /**
     * Loads a class from the NSG class loader without initialising it.
     * Logs a warning and returns {@code null} if the class is missing.
     */
    public static Class<?> load(ClassLoader loader, String name) {
        try {
            return Class.forName(name, false, loader);
        } catch (ClassNotFoundException e) {
            Log.w(TAG, "Nsg: class not found in NSG v4.8.17: " + name);
            return null;
        }
    }
}
