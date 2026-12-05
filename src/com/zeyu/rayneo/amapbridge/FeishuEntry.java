package com.zeyu.rayneo.amapbridge;

/** Feature routing must not let optional integration failures disable navigation/music. */
public final class FeishuEntry {
    public interface Installer {
        void producer(ClassLoader loader)throws Exception;
        void dashboard(ClassLoader loader)throws Exception;
        void failed(String feature,Throwable failure);
    }
    private FeishuEntry(){}
    public static void install(String pkg,String process,ClassLoader loader,Installer installer) {
        // Both integrations are process-local. Installing against widget/sandbox
        // processes can replace the shared channel state without a real owner.
        if(!PackageProcessMatch.isMainProcess(pkg,process))return;
        String feature="com.ss.android.lark".equals(pkg)?"producer":
            "com.rayneo.venus.pub".equals(pkg)?"dashboard":null;
        if(feature==null)return;
        try {
            if("producer".equals(feature))installer.producer(loader);
            else installer.dashboard(loader);
        }catch(Exception|LinkageError failure){installer.failed(feature,failure);}
    }
}
