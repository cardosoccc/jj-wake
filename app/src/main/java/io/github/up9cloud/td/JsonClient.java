package io.github.up9cloud.td;

public class JsonClient {
    static {
        try {
            System.loadLibrary("tdjson");
        } catch (UnsatisfiedLinkError e) {
            e.printStackTrace();
        }
    }

    // New TDLib API
    public static native int td_create_client_id();
    public static native void td_send(int clientId, String request);
    public static native String td_receive(double timeout);
    public static native String td_execute(String request);

    // Legacy JSON client API
    public static native long td_json_client_create();
    public static native void td_json_client_send(long client, String request);
    public static native String td_json_client_receive(long client, double timeout);
    public static native String td_json_client_execute(long client, String request);
    public static native void td_json_client_destroy(long client);
}
