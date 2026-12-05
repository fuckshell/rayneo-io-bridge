package com.zeyu.rayneo.amapbridge;

/** Inputs must come from Android sender identity and PackageManager, not extras. */
public final class TrustedSender {
    private TrustedSender(){}
    public static boolean matches(String expected,int uid,String sentPackage,String[] packages) {
        return expected!=null&&uid>=10000&&uid<100000&&expected.equals(sentPackage)
            &&packages!=null&&packages.length==1&&expected.equals(packages[0]);
    }
}
