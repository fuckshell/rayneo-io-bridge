package com.zeyu.rayneo.amapbridge;

/** Read scalar fields without depending on the position or length of the JSON/body. */
final class NavEnvelope {
    static int number(byte[] data, int field) {
        if (data == null) return -1;
        int cursor = 0;
        while (cursor < data.length) {
            int tag = data[cursor++] & 255;
            if (tag == 0 || (tag & 128) != 0) return -1;
            int wire = tag & 7;
            if (wire != 0 && wire != 2) return -1;
            long value = 0;
            int shift = 0;
            int part;
            do {
                if (cursor == data.length || shift >= 35) return -1;
                part = data[cursor++] & 255;
                value |= (long)(part & 127) << shift;
                shift += 7;
            } while ((part & 128) != 0);
            if (value > Integer.MAX_VALUE) return -1;
            if (wire == 0 && tag >>> 3 == field) return (int)value;
            if (wire == 2) {
                if (value > data.length - cursor) return -1;
                cursor += (int)value;
            }
        }
        return -1;
    }
}
