package io.evanescia.agydroid.core.runtime;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Standalone stdio peer so process survival/termination is observable on any desktop JVM. */
public final class Phase6AcpPeer {
    public static void main(String[] args) throws Exception {
        if (args[0].equals("sleep")) { Thread.sleep(30000); return; }
        Pattern idPattern = Pattern.compile("\"id\"\\s*:\\s*(\\d+)");
        Pattern methodPattern = Pattern.compile("\"method\"\\s*:\\s*\"([^\"]+)\"");
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        String pending = null;
        for (String line; (line = in.readLine()) != null;) {
            Matcher method = methodPattern.matcher(line), ids = idPattern.matcher(line);
            if (!method.find()) continue;
            String id = ids.find() ? ids.group(1) : null;
            String result;
            switch (method.group(1)) {
                case "initialize": result = "{\"protocolVersion\":1,\"agentCapabilities\":{},\"authMethods\":[]}"; break;
                case "session/new": result = "{\"sessionId\":\"phase6\"}"; break;
                case "session/list": result = "{\"sessions\":[]}"; break;
                case "session/prompt":
                    pending = id;
                    new java.io.File(args[1]).createNewFile();
                    continue;
                case "session/cancel":
                    if (args[0].equals("ignore") || pending == null) continue;
                    String reason = args[0].equals("cooperate") ? "cancelled" : "end_turn";
                    result = "{\"stopReason\":\"" + reason + "\"}"; id = pending; pending = null; break;
                default: result = "{}"; break;
            }
            if (id != null) System.out.println("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}");
        }
    }
}
