package com.vmichalak.sonoscontroller;

import android.os.SystemClock;
import android.util.Log;
import com.vmichalak.sonoscontroller.exception.SonosControllerException;
import com.vmichalak.sonoscontroller.exception.UPnPSonosControllerException;
import okhttp3.*;
import org.apache.commons.text.StringEscapeUtils;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

class CommandBuilder {
    private static final String TAG = "SonosController";
    private static final int    SOAP_PORT                    = 1400;
    private static final String TRANSPORT_ENDPOINT           = "/MediaRenderer/AVTransport/Control";
    private static final String TRANSPORT_SERVICE            = "urn:schemas-upnp-org:service:AVTransport:1";
    private static final String RENDERING_ENDPOINT           = "/MediaRenderer/RenderingControl/Control";
    private static final String RENDERING_SERVICE            = "urn:schemas-upnp-org:service:RenderingControl:1";
    private static final String DEVICE_ENDPOINT              = "/DeviceProperties/Control";
    private static final String DEVICE_SERVICE               = "urn:schemas-upnp-org:service:DeviceProperties:1";
    private static final String CONTENT_DIRECTORY_ENDPOINT   = "/MediaServer/ContentDirectory/Control";
    private static final String CONTENT_DIRECTORY_SERVICE    = "urn:schemas-upnp-org:service:ContentDirectory:1";
    private static final String ZONE_GROUP_TOPOLOGY_ENDPOINT = "/ZoneGroupTopology/Control";
    private static final String ZONE_GROUP_TOPOLOGY_SERVICE  = "urn:upnp-org:serviceId:ZoneGroupTopology";

	public static final String RADIO_STATIONS="FV:0";
	public static final String RADIO_SHOWS="FV:1";
	public static final String SONOS_FAVORITES="FV:2";
    
    private static final HashMap<Integer, String> ERROR_DESCRIPTION_MAP = new HashMap<Integer, String>();

    static {
        ERROR_DESCRIPTION_MAP.put(400, "Bad Request");
        ERROR_DESCRIPTION_MAP.put(401, "Invalid Action");
        ERROR_DESCRIPTION_MAP.put(402, "Invalid Args");
        ERROR_DESCRIPTION_MAP.put(404, "Invalid Var");
        ERROR_DESCRIPTION_MAP.put(412, "Precondition Failed");
        ERROR_DESCRIPTION_MAP.put(501, "Action Failed");
        ERROR_DESCRIPTION_MAP.put(600, "Argument Value Invalid");
        ERROR_DESCRIPTION_MAP.put(601, "Argument Value Out of Range");
        ERROR_DESCRIPTION_MAP.put(602, "Option Action Not Implemented");
        ERROR_DESCRIPTION_MAP.put(603, "Out Of Memory");
        ERROR_DESCRIPTION_MAP.put(604, "Human Intervention Required");
        ERROR_DESCRIPTION_MAP.put(605, "String Argument Too Long");
        ERROR_DESCRIPTION_MAP.put(606, "Action Not Authorized");
        ERROR_DESCRIPTION_MAP.put(607, "Signature Failure");
        ERROR_DESCRIPTION_MAP.put(608, "Signature Missing");
        ERROR_DESCRIPTION_MAP.put(609, "Not Encrypted");
        ERROR_DESCRIPTION_MAP.put(610, "Invalid Sequence");
        ERROR_DESCRIPTION_MAP.put(611, "Invalid Control Url");
        ERROR_DESCRIPTION_MAP.put(612, "No Such Session");
        ERROR_DESCRIPTION_MAP.put(701, "Invalid transition");
        ERROR_DESCRIPTION_MAP.put(702, "No content");
        ERROR_DESCRIPTION_MAP.put(712, "Unsupported Play Mode");
        ERROR_DESCRIPTION_MAP.put(714, "Illegal MIME-Type");
        ERROR_DESCRIPTION_MAP.put(1023, "Transport locked / read-only transport");
    }

    private static OkHttpClient httpClient;

    private final String endpoint;
    private final String service;
    private final String action;
    private final HashMap<String, String> bodyEntries = new HashMap<String, String>();

    public CommandBuilder(String endpoint, String service, String action) {
        this.endpoint = endpoint;
        this.service = service;
        this.action = action;
    }

    public static CommandBuilder transport(String action) {
        return new CommandBuilder(TRANSPORT_ENDPOINT, TRANSPORT_SERVICE, action);
    }

    public static CommandBuilder rendering(String action) {
        return new CommandBuilder(RENDERING_ENDPOINT, RENDERING_SERVICE, action);
    }

    public static CommandBuilder device(String action) {
        return new CommandBuilder(DEVICE_ENDPOINT, DEVICE_SERVICE, action);
    }

    public static CommandBuilder contentDirectory(String action) {
        return new CommandBuilder(CONTENT_DIRECTORY_ENDPOINT, CONTENT_DIRECTORY_SERVICE, action);
    }

    public static CommandBuilder zoneGroupTopology(String action) {
        return new CommandBuilder(ZONE_GROUP_TOPOLOGY_ENDPOINT, ZONE_GROUP_TOPOLOGY_SERVICE, action);
    }

    public static String download(String ip, String url) throws IOException, SonosControllerException {
        String uri = "http://" + ip + ":" + SOAP_PORT + "/" + url;
        Request request = new Request.Builder().url(uri).get().build();
        String response = getHttpClient().newCall(request).execute().body().string();
        handleError(ip, response);
        return response;
    }

    public CommandBuilder put(String key, String value) {
        if(!isEscaped(value)) {
            value = StringEscapeUtils.escapeXml11(value);
        }
        this.bodyEntries.put(key, value);
        return this;
    }

    public String executeOn(String ip) throws IOException, SonosControllerException {
        String uri = "http://" + ip + ":" + SOAP_PORT + this.endpoint;
        String content = "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\""
                + " s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
                + "<u:" + this.action + " xmlns:u=\"" + this.service + "\">"
                + this.getBody()
                + "</u:" + this.action + ">"
                + "</s:Body></s:Envelope>";
        RequestBody body = RequestBody.create(MediaType.parse("application/text"), content.getBytes("UTF-8"));
        Request request = new Request.Builder().url(uri).addHeader("Content-Type", "text/xml")
                .addHeader("SOAPACTION", this.service + "#" + this.action).post(body).build();
        long startedAt = SystemClock.elapsedRealtime();
        logCommand("→", ip, describeArguments(), -1, 0);
        try (Response httpResponse = getHttpClient().newCall(request).execute()) {
            ResponseBody responseBody = httpResponse.body();
            String response = responseBody == null ? "" : responseBody.string();
            response = unescape(response);
            long elapsedMs = SystemClock.elapsedRealtime() - startedAt;
            try {
                handleError(ip, response);
            } catch (UPnPSonosControllerException error) {
                Log.w(TAG, "← " + ip + " " + action + " UPnP " + error.getErrorCode()
                        + " (" + error.getErrorDescription() + "), HTTP " + httpResponse.code()
                        + ", " + elapsedMs + "ms");
                throw error;
            }
            if (!httpResponse.isSuccessful()) {
                Log.w(TAG, "← " + ip + " " + action + " HTTP " + httpResponse.code()
                        + " without UPnP fault, " + elapsedMs + "ms, responseBytes=" + response.length());
                throw new SonosControllerException(
                        "HTTP " + httpResponse.code() + " received for Sonos " + action + " from " + ip);
            }
            logCommand("←", ip, describeResponse(response), httpResponse.code(), elapsedMs);
            return response;
        } catch (IOException error) {
            long elapsedMs = SystemClock.elapsedRealtime() - startedAt;
            Log.e(TAG, "× " + ip + " " + action + " network failure after " + elapsedMs
                    + "ms: " + error.getClass().getSimpleName() + ": " + error.getMessage());
            throw error;
        }
    }

    private void logCommand(String direction, String ip, String details, int httpCode, long elapsedMs) {
        String message = direction + " " + ip + " " + action
                + (details.isEmpty() ? "" : " " + details)
                + (httpCode < 0 ? "" : " HTTP " + httpCode + " " + elapsedMs + "ms");
        if (isPollingAction()) Log.v(TAG, message); else Log.d(TAG, message);
    }

    private boolean isPollingAction() {
        return "GetTransportInfo".equals(action)
                || "GetPositionInfo".equals(action)
                || "GetVolume".equals(action);
    }

    private String describeArguments() {
        StringBuilder summary = new StringBuilder();
        for (Map.Entry<String, String> entry : bodyEntries.entrySet()) {
            String key = entry.getKey();
            if ("InstanceID".equals(key) || "Channel".equals(key) || "Speed".equals(key)) continue;
            if (summary.length() > 0) summary.append(' ');
            summary.append(key).append('=');
            if ("CurrentURIMetaData".equals(key)) {
                summary.append("<metadata:").append(entry.getValue().length()).append(" chars>");
            } else if (key.toUpperCase().contains("URI")) {
                summary.append(redactUri(entry.getValue()));
            } else {
                String value = entry.getValue();
                summary.append(value.length() > 120 ? value.substring(0, 120) + "…" : value);
            }
        }
        return summary.toString();
    }

    private String describeResponse(String response) {
        try {
            if ("GetTransportInfo".equals(action)) {
                return "state=" + ParserHelper.findOne(
                        "<CurrentTransportState>(.*)</CurrentTransportState>", response);
            }
            if ("GetPositionInfo".equals(action)) {
                String position = ParserHelper.findOne("<RelTime>(.*)</RelTime>", response);
                String track = ParserHelper.findOne("<Track>(.*)</Track>", response);
                return "track=" + track + " position=" + position;
            }
        } catch (RuntimeException ignored) {
            // A concise byte count is still useful when an OEM response differs.
        }
        return "responseBytes=" + response.length();
    }

    private static String redactUri(String value) {
        int query = value.indexOf('?');
        if (query < 0) return value.length() > 160 ? value.substring(0, 160) + "…" : value;
        return value.substring(0, query) + "?<redacted>";
    }

    protected static void handleError(String ip, String response) throws SonosControllerException {
        if(!response.contains("errorCode")) { return; }
        int errorCode = Integer.parseInt(ParserHelper.findOne("<errorCode>([0-9]*)</errorCode>", response));
        String desc = ERROR_DESCRIPTION_MAP.get(errorCode);
        throw new UPnPSonosControllerException(
                "UPnP Error " + errorCode +" (" + desc + ") received from " + ip,
                errorCode, desc, response);
    }

    protected String getBody() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry entry : bodyEntries.entrySet()) {
            sb.append("<").append(entry.getKey()).append(">").append(entry.getValue()).append("</").append(entry.getKey()).append(">");
        }
        return sb.toString();
    }

    private static OkHttpClient getHttpClient() {
        // Bounded timeouts: a sleeping/unreachable Sonos must never block the
        // caller (the audiobook player's looper thread) indefinitely.
        if(httpClient == null) {
            httpClient = new OkHttpClient.Builder()
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(5, TimeUnit.SECONDS)
                    .writeTimeout(5, TimeUnit.SECONDS)
                    .build();
        }
        return httpClient;
    }

    // This method correct some strange behaviour (multiple escaped string) with the getQueue method.
    private static String unescape(String s) {
        String tmp = s;
        while (isEscaped(tmp)) {
            tmp = StringEscapeUtils.unescapeXml(tmp);
        }
        return tmp;
    }

    private static boolean isEscaped(String s) {
        return s.contains("&amp;")
                || s.contains("&lt;")
                || s.contains("&gt;")
                || s.contains("&quot;")
                || s.contains("&apos;");
    }
}
