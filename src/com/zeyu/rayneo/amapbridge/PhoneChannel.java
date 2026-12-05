package com.zeyu.rayneo.amapbridge;
import android.app.BroadcastOptions;
import android.content.*;
import android.os.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

public final class PhoneChannel {
    public static final String ACTION="com.zeyu.rayneo.TNV1_REQUEST_V3";
    public interface Callback { void complete(JSONObject response, Exception error); }

    /** Keep the IPC boundary diagnosable when Android only exposes a null message. */
    static String describe(Throwable error) {
        if (error == null) return "<none>";
        StringWriter buffer = new StringWriter();
        error.printStackTrace(new PrintWriter(buffer));
        return buffer.toString();
    }

    /** Compact diagnostic suitable for the bounded JSON response body. */
    static String errorMessage(Throwable error) {
        if (error == null) return "<none>";
        StringBuilder text = new StringBuilder(error.getClass().getSimpleName());
        String message = error.getMessage();
        if (message != null && !message.trim().isEmpty()) text.append(": ").append(message.trim());
        Throwable cause = error.getCause();
        int depth = 0;
        while (cause != null && depth++ < 3) {
            text.append("; cause=").append(cause.getClass().getSimpleName());
            String causeMessage = cause.getMessage();
            if (causeMessage != null && !causeMessage.trim().isEmpty()) text.append(": ").append(causeMessage.trim());
            cause = cause.getCause();
        }
        return text.toString();
    }

    /**
     * Ordered broadcasts are intentionally asynchronous here.  A synchronous
     * request would block the only navigation worker while the receiver is
     * busy, turning a 5 Hz stream into an unbounded queue.
     */
    public static void requestAsync(final Context context, final JSONObject value, final Callback callback) {
        if(callback==null)return;
        final Handler main=new Handler(Looper.getMainLooper());
        final AtomicBoolean finished=new AtomicBoolean(false);
        final Runnable timeout=()->finish(callback,finished,null,new IOException("host response timeout"));
        try {
            if(Build.VERSION.SDK_INT<34)throw new IOException("sender identity requires Android 14");
            if(context==null||Looper.myLooper()==Looper.getMainLooper())throw new IOException("worker context required");
            String payload=value.toString();
            if(payload.getBytes(StandardCharsets.UTF_8).length>4096)throw new IOException("request too large");
            Intent intent=new Intent(ACTION).setPackage("com.rayneo.venus.pub")
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND).putExtra("request",payload);
            try {
                context.sendOrderedBroadcast(intent,null,BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle(),
                    new BroadcastReceiver(){public void onReceive(Context c,Intent i){
                        try {
                            String response=getResultData();
                            if(response==null||response.getBytes(StandardCharsets.UTF_8).length>4096)throw new IOException("host unavailable");
                            JSONObject j=new JSONObject(response);
                            if(!j.optBoolean("ok"))throw new IOException(j.optString("error","bridge rejected request"));
                            finish(callback,finished,j,null);
                        } catch(Exception e){finish(callback,finished,null,e);}
                    }}, main,0,null,null);
            } catch (Throwable orderedError) {
                if (!BroadcastTransportPolicy.shouldFallbackToUnordered(orderedError)) {
                    if (orderedError instanceof Exception) throw (Exception) orderedError;
                    throw new IOException("ordered broadcast failed", orderedError);
                }
                android.util.Log.w("RayNeoTNV1", "ordered broadcast rejected; using unordered compatibility transport", orderedError);
                context.sendBroadcast(intent, null, BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle());
                finish(callback, finished, new JSONObject().put("ok", true).put("accepted", true)
                    .put("transport", "unordered"), null);
            }
            main.postDelayed(timeout,2500);
        } catch(Exception e){finish(callback,finished,null,e);}
    }

    private static void finish(Callback callback,AtomicBoolean finished,JSONObject response,Exception error){
        if(!finished.compareAndSet(false,true))return;
        callback.complete(response,error);
    }

    public static JSONObject request(Context context, JSONObject value) throws Exception {
        if(Build.VERSION.SDK_INT<34) throw new IOException("sender identity requires Android 14");
        if(context==null || Looper.myLooper()==Looper.getMainLooper()) throw new IOException("worker context required");
        String payload=value.toString();
        if(payload.getBytes(StandardCharsets.UTF_8).length>4096) throw new IOException("request too large");
        CompletableFuture<String> result=new CompletableFuture<>();
        Intent intent=new Intent(ACTION).setPackage("com.rayneo.venus.pub")
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND).putExtra("request",payload);
        // System-provided UID, not a sender-controlled extra, authenticates the peer.
        try {
            context.sendOrderedBroadcast(intent,null,BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle(),
                new BroadcastReceiver(){public void onReceive(Context c,Intent i){result.complete(getResultData());}},
                new Handler(Looper.getMainLooper()),0,null,null);
        } catch (Throwable orderedError) {
            if (!BroadcastTransportPolicy.shouldFallbackToUnordered(orderedError)) throw orderedError;
            android.util.Log.w("RayNeoTNV1", "ordered broadcast rejected; using unordered compatibility transport", orderedError);
            context.sendBroadcast(intent, null, BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle());
            return new JSONObject().put("ok", true).put("accepted", true).put("transport", "unordered");
        }
        String response=result.get(2500,TimeUnit.MILLISECONDS);
        if(response==null || response.getBytes(StandardCharsets.UTF_8).length>4096) throw new IOException("host unavailable");
        JSONObject j=new JSONObject(response);
        if(!j.optBoolean("ok")) throw new IOException(j.optString("error","bridge rejected request"));
        return j;
    }
}
