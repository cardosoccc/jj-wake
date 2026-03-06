package com.jjwake;

// Thin re-export so our code can reference com.jjwake.JsonClient
public class JsonClient {
    static {
        try {
            System.loadLibrary("tdjson");
        } catch (UnsatisfiedLinkError e) {
            e.printStackTrace();
        }
    }

    public static long td_json_client_create() {
        return io.github.up9cloud.td.JsonClient.td_json_client_create();
    }

    public static void td_json_client_send(long client, String request) {
        io.github.up9cloud.td.JsonClient.td_json_client_send(client, request);
    }

    public static String td_json_client_receive(long client, double timeout) {
        return io.github.up9cloud.td.JsonClient.td_json_client_receive(client, timeout);
    }

    public static String td_json_client_execute(long client, String request) {
        return io.github.up9cloud.td.JsonClient.td_json_client_execute(client, request);
    }

    public static void td_json_client_destroy(long client) {
        io.github.up9cloud.td.JsonClient.td_json_client_destroy(client);
    }
}
