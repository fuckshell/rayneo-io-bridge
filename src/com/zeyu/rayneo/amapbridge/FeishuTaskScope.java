package com.zeyu.rayneo.amapbridge;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;

/** Independent scope evidence is bound to the exact app version and account. */
public final class FeishuTaskScope {
    private final File evidence;
    private final int version;
    public FeishuTaskScope(File evidence,int version){this.evidence=evidence;this.version=version;}
    public boolean allows(String user,String tenant) {
        try {
            if(user==null||tenant==null||user.isEmpty()||tenant.isEmpty()||!evidence.isFile()||evidence.length()>1048576)return false;
            byte[] bytes=Files.readAllBytes(evidence.toPath());
            if(bytes.length>1048576)return false;
            String[] lines=new String(bytes,StandardCharsets.UTF_8).split("\n",-1);
            if(lines.length!=7||!lines[6].isEmpty()||!"1".equals(lines[0])||!Integer.toString(version).equals(lines[1])
                ||!hash(user).equals(lines[2])||!hash(tenant).equals(lines[3]))return false;
            Set<String> api=ids(lines[4]),ui=ids(lines[5]);
            return api!=null&&ui!=null&&api.equals(ui);
        }catch(Exception e){return false;}
    }
    private static Set<String> ids(String line) {
        Set<String> values=new HashSet<>();
        if(line.isEmpty())return values;
        String[] parts=line.split(",",-1);if(parts.length>10000)return null;
        for(String part:parts)if(!part.matches("[0-9a-f]{64}")||!values.add(part))return null;
        return values;
    }
    public static String hash(String value) {
        try {
            byte[] bytes=MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder text=new StringBuilder(64);
            for(byte b:bytes)text.append(Character.forDigit((b>>>4)&15,16)).append(Character.forDigit(b&15,16));
            return text.toString();
        }catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
}
