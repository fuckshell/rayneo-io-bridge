package com.zeyu.rayneo.amapbridge;

/** Small, bounded diagnostics for the versioned AJX ModuleNavi boundary. */
final class ModuleNaviArgumentPolicy {
    private ModuleNaviArgumentPolicy() { }

    static String payload(Object[] args) {
        if (args == null) return "";
        for (Object arg : args) {
            if (arg instanceof CharSequence) return String.valueOf(arg);
        }
        return "";
    }

    static String summary(Object[] args) {
        if (args == null) return "null";
        StringBuilder out = new StringBuilder("count=").append(args.length).append(" [");
        for (int i = 0; i < args.length; i++) {
            if (i > 0) out.append(", ");
            Object arg = args[i];
            if (arg == null) {
                out.append("null");
            } else if (arg instanceof CharSequence || arg instanceof Number || arg instanceof Boolean) {
                String value = String.valueOf(arg);
                if (value.length() > 64) value = value.substring(0, 64) + "...";
                out.append(arg.getClass().getSimpleName()).append('=').append(value);
            } else {
                out.append(arg.getClass().getName());
            }
        }
        return out.append(']').toString();
    }
}
