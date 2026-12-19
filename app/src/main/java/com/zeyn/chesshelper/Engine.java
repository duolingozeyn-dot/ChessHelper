package com.zeyn.chesshelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/** Asks free online Stockfish services for the best move. Blocking: call from a worker thread. */
final class Engine {
    private Engine() {
    }

    static final class Result {
        String uci;       // e.g. "e2e4" or "e7e8q"
        String eval = ""; // human readable, from White's point of view
        String source = "";
    }

    private static final java.util.concurrent.ExecutorService POOL = java.util.concurrent.Executors.newCachedThreadPool();
    private static final java.util.HashMap<String, Result> CACHE = new java.util.HashMap<>();

    /** Asks all services at once and returns the first good answer. */
    static Result best(String fen) throws Exception {
        synchronized (CACHE) {
            Result c = CACHE.get(fen);
            if (c != null) return c;
        }
        java.util.concurrent.ExecutorCompletionService<Result> cs = new java.util.concurrent.ExecutorCompletionService<>(POOL);
        final String f = fen;
        java.util.List<java.util.concurrent.Future<Result>> fl = new java.util.ArrayList<>();
        fl.add(cs.submit(() -> lichessCloud(f)));
        fl.add(cs.submit(() -> chessApi(f)));
        fl.add(cs.submit(() -> stockfishOnline(f)));
        Exception last = null;
        Result won = null;
        for (int i = 0; i < fl.size(); i++) {
            try {
                Result r = cs.take().get();
                if (r != null) {
                    won = r;
                    break;
                }
            } catch (java.util.concurrent.ExecutionException e) {
                last = e;
            }
        }
        for (java.util.concurrent.Future<Result> x : fl) x.cancel(true);
        if (won != null) {
            synchronized (CACHE) {
                CACHE.put(fen, won);
            }
            return won;
        }
        if (last != null) throw last;
        return null;
    }

    private static String http(String url, String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(12000);
        c.setRequestProperty("User-Agent", "ChessHelper/1.0");
        if (body != null) {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            OutputStream os = c.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.close();
        }
        int code = c.getResponseCode();
        if (code != 200) {
            c.disconnect();
            return null;
        }
        InputStream in = c.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        c.disconnect();
        return bo.toString("UTF-8");
    }

    private static boolean validUci(String s) {
        return s != null && s.length() >= 4 && s.charAt(0) >= 'a' && s.charAt(0) <= 'h'
                && s.charAt(1) >= '1' && s.charAt(1) <= '8' && s.charAt(2) >= 'a' && s.charAt(2) <= 'h'
                && s.charAt(3) >= '1' && s.charAt(3) <= '8';
    }

    private static Result chessApi(String fen) throws Exception {
        JSONObject req = new JSONObject();
        req.put("fen", fen);
        req.put("depth", 11);
        req.put("variants", 1);
        String body = http("https://chess-api.com/v1", req.toString());
        if (body == null) return null;
        JSONObject o = new JSONObject(body);
        String mv = o.optString("lan", "");
        if (!validUci(mv)) mv = o.optString("move", "");
        if (!validUci(mv) && o.has("from") && o.has("to")) mv = o.optString("from") + o.optString("to");
        if (!validUci(mv)) return null;
        Result r = new Result();
        r.uci = mv.length() > 5 ? mv.substring(0, 5) : mv;
        r.source = "Stockfish";
        if (!o.isNull("mate") && o.has("mate") && !o.optString("mate").equals("null")) {
            r.eval = "мат в " + Math.abs(o.optInt("mate"));
        } else if (o.has("eval")) {
            double e = o.optDouble("eval", 0);
            r.eval = (e >= 0 ? "+" : "") + String.format(java.util.Locale.US, "%.2f", e);
        }
        return r;
    }

    private static Result lichessCloud(String fen) throws Exception {
        String body = http("https://lichess.org/api/cloud-eval?multiPv=1&fen=" + URLEncoder.encode(fen, "UTF-8"), null);
        if (body == null) return null;
        JSONObject o = new JSONObject(body);
        JSONArray pvs = o.optJSONArray("pvs");
        if (pvs == null || pvs.length() == 0) return null;
        JSONObject pv = pvs.getJSONObject(0);
        String mv = pv.optString("moves", "").split(" ")[0];
        if (!validUci(mv)) return null;
        Result r = new Result();
        r.uci = mv;
        r.source = "Lichess";
        if (pv.has("mate")) r.eval = "мат в " + Math.abs(pv.optInt("mate"));
        else r.eval = String.format(java.util.Locale.US, "%+.2f", pv.optInt("cp", 0) / 100.0);
        return r;
    }

    private static Result stockfishOnline(String fen) throws Exception {
        String body = http("https://stockfish.online/api/s/v2.php?depth=10&fen=" + URLEncoder.encode(fen, "UTF-8"), null);
        if (body == null) return null;
        JSONObject o = new JSONObject(body);
        if (!o.optBoolean("success", false)) return null;
        String[] parts = o.optString("bestmove", "").split(" ");
        String mv = parts.length > 1 ? parts[1] : "";
        if (!validUci(mv)) return null;
        Result r = new Result();
        r.uci = mv;
        r.source = "Stockfish";
        if (o.has("evaluation") && !o.isNull("evaluation")) {
            r.eval = String.format(java.util.Locale.US, "%+.2f", o.optDouble("evaluation", 0));
        }
        return r;
    }
}
