package ru.meloman.pad;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.*;

public class LocalMelomanServer {

    private final Context context;
    private final int port;
    private ServerSocket serverSocket;
    private volatile boolean running = false;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final String[] BAD_WORDS = {"remix", "ремикс", "cover", "кавер", "karaoke", "караоке", "minus", "минус", "ringtone", "рингтон"};

    public LocalMelomanServer(Context context, int port) {
        this.context = context;
        this.port = port;
        trustAllCertificates();
    }

    private void trustAllCertificates() {
        try {
            TrustManager[] trustAllCerts = new TrustManager[]{
                new X509TrustManager() {
                    public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                    public void checkClientTrusted(X509Certificate[] certs, String authType) {}
                    public void checkServerTrusted(X509Certificate[] certs, String authType) {}
                }
            };
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, trustAllCerts, new SecureRandom());
            HttpsURLConnection.setDefaultSSLSocketFactory(sc.getSocketFactory());
            HttpsURLConnection.setDefaultHostnameVerifier((hostname, session) -> true);
        } catch (Exception ignored) {}
    }

    public void startServer() {
        running = true;
        new Thread(() -> {
            try {
                serverSocket = new ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"));
                while (running) {
                    Socket client = serverSocket.accept();
                    pool.execute(() -> handleClient(client));
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        }).start();
    }

    public void stopServer() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {}
    }

    private void handleClient(Socket socket) {
        try (InputStream in = socket.getInputStream();
             OutputStream out = socket.getOutputStream()) {

            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String requestLine = reader.readLine();
            if (requestLine == null || requestLine.isEmpty()) return;

            Map<String, String> reqHeaders = new HashMap<>();
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    reqHeaders.put(line.substring(0, idx).trim().toLowerCase(), line.substring(idx + 1).trim());
                }
            }

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String fullPath = parts[1];

            String path = fullPath;
            String queryStr = "";
            int qIdx = fullPath.indexOf('?');
            if (qIdx >= 0) {
                path = fullPath.substring(0, qIdx);
                queryStr = fullPath.substring(qIdx + 1);
            }
            Map<String, String> params = parseQuery(queryStr);

            if (path.equals("/api/ping")) {
                sendJson(out, "{\"ok\":true,\"version\":\"3.0-android\"}");
            } else if (path.equals("/api/search")) {
                handleSearch(out, params);
            } else if (path.equals("/api/stream")) {
                handleStream(out, params, reqHeaders);
            } else {
                serveAsset(out, path);
            }
        } catch (Exception ignored) {
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private void serveAsset(OutputStream out, String path) throws IOException {
        if (path.equals("/") || path.isEmpty()) path = "/index.html";
        String assetName = path.startsWith("/") ? path.substring(1) : path;
        try (InputStream is = context.getAssets().open(assetName)) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] data = new byte[8192];
            int n;
            while ((n = is.read(data)) != -1) buffer.write(data, 0, n);
            byte[] body = buffer.toByteArray();

            String mime = "text/html; charset=utf-8";
            if (assetName.endsWith(".js")) mime = "application/javascript; charset=utf-8";
            else if (assetName.endsWith(".css")) mime = "text/css; charset=utf-8";
            else if (assetName.endsWith(".json")) mime = "application/json; charset=utf-8";

            String headers = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: " + mime + "\r\n" +
                    "Content-Length: " + body.length + "\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Cache-Control: no-store\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.UTF_8));
            out.write(body);
            out.flush();
        } catch (FileNotFoundException e) {
            String msg = "404 Not Found";
            String headers = "HTTP/1.1 404 Not Found\r\nContent-Length: " + msg.length() + "\r\n\r\n" + msg;
            out.write(headers.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void handleSearch(OutputStream out, Map<String, String> params) throws Exception {
        String q = params.getOrDefault("q", "").trim();
        String mode = params.getOrDefault("mode", "exact").trim();

        JSONObject matchedSong = null;
        JSONArray candidates = new JSONArray();
        List<JSONObject> tracks = new ArrayList<>();

        if (!q.isEmpty()) {
            if ("lyrics".equals(mode)) {
                candidates = resolveSongByLyrics(q);
                if (candidates.length() > 0) {
                    matchedSong = candidates.getJSONObject(0);
                    String exactQ = matchedSong.getString("artist") + " " + matchedSong.getString("title");
                    tracks = searchMuzofond(exactQ);
                }
                if (tracks.isEmpty()) {
                    tracks = searchMuzofond(q);
                }
            } else {
                tracks = searchMuzofond(q);
            }
        }

        Set<String> seen = new HashSet<>();
        JSONArray uniqueTracks = new JSONArray();
        for (JSONObject t : tracks) {
            String key = (t.optString("artist") + "-" + t.optString("title")).toLowerCase();
            if (!seen.contains(key)) {
                seen.add(key);
                uniqueTracks.put(t);
                if (uniqueTracks.length() >= 15) break;
            }
        }

        JSONObject resp = new JSONObject();
        resp.put("tracks", uniqueTracks);
        resp.put("matchedSong", matchedSong != null ? matchedSong : JSONObject.NULL);
        resp.put("candidates", candidates);
        sendJson(out, resp.toString());
    }

    private JSONArray resolveSongByLyrics(String phrase) {
        List<JSONObject> list = new ArrayList<>();
        try {
            String qEnc = URLEncoder.encode(phrase, "UTF-8");
            String raw = fetchUrl("https://lrclib.net" + qEnc, 5000, "application/json");
            JSONArray items = new JSONArray(raw);
            String phraseLow = phrase.toLowerCase().trim();

            List<JSONObject> sorted = new ArrayList<>();
            for (int i = 0; i < items.length(); i++) sorted.add(items.getJSONObject(i));

            sorted.sort((a, b) -> Integer.compare(scoreLrc(a, phraseLow), scoreLrc(b, phraseLow)));

            for (int i = 0; i < Math.min(5, sorted.size()); i++) {
                JSONObject it = sorted.get(i);
                String artist = it.optString("artistName", "").trim();
                String title = it.optString("trackName", "").trim();
                if (!artist.isEmpty() && !title.isEmpty() && isCleanOriginal(title, artist)) {
                    JSONObject c = new JSONObject();
                    c.put("artist", artist);
                    c.put("title", title);
                    c.put("via", "LRCLIB");
                    list.add(c);
                }
            }
        } catch (Exception ignored) {}

        if (list.isEmpty()) {
            try {
                String qEnc = URLEncoder.encode(phrase, "UTF-8");
                String rawG = fetchUrl("https://genius.com" + qEnc, 5000, "application/json");
                JSONObject dataG = new JSONObject(rawG);
                JSONArray sections = dataG.getJSONObject("response").getJSONArray("sections");
                for (int i = 0; i < sections.length(); i++) {
                    JSONObject sec = sections.getJSONObject(i);
                    String type = sec.optString("type");
                    if ("top_hit".equals(type) || "lyric".equals(type) || "song".equals(type)) {
                        JSONArray hits = sec.getJSONArray("hits");
                        for (int j = 0; j < hits.length(); j++) {
                            JSONObject res = hits.getJSONObject(j).getJSONObject("result");
                            String title = res.optString("title", "").trim();
