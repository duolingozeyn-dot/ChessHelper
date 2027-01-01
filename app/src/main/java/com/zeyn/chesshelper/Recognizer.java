package com.zeyn.chesshelper;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * Reads a chess position from a screenshot. Pure Java (works on int[] ARGB pixels) so it can be tested
 * without Android. The piece shapes are learned from the starting position, so any piece set works.
 *
 * Squares are indexed rank * 8 + file, rank 0 = first rank (white side), file 0 = a.
 */
final class Recognizer {
    static final int G = 16;                 // each cell is reduced to a G x G grid
    static final int DIFF_T = 40;
    static final int SAT_T = 60;   // pieces are grey, boards and highlights are coloured            // colour distance that makes a pixel "piece"
    static final float EMPTY_FRAC = 0.09f;   // less foreground than this: empty square
    static final float MAX_DIST = 0.30f;     // worse match than this: unknown piece
    static final String PIECES = "PNBRQKpnbrqk";

    static final String[] START_RANKS = {"RNBQKBNR", "PPPPPPPP", "........", "........",
            "........", "........", "pppppppp", "rnbqkbnr"};

    /** Board rectangle on the screenshot: left, top, side length in pixels. */
    float fx, fy, fs;

    boolean learned;
    boolean whiteAtBottom = true;
    final ArrayList<byte[]>[] samples;
    float emptyThr = EMPTY_FRAC;   // adapted while learning
    float lumThr = 128;   // mean brightness of piece pixels: above = white piece
    int unknown;      // number of cells that could not be recognized in the last read

    @SuppressWarnings("unchecked")
    Recognizer() {
        samples = new ArrayList[12];
        for (int i = 0; i < 12; i++) samples[i] = new ArrayList<>();
    }

    void setFrame(float x, float y, float side) {
        fx = x;
        fy = y;
        fs = side;
    }

    // ---------- cell analysis ----------

    static final class Cell {
        byte[] mask = new byte[G * G];
        float frac;
        float lum;
        float purity;
    }

    // integral images, so that the average colour of any rectangle costs four lookups
    private int[] iR = new int[0], iG = new int[0], iB = new int[0];
    private int iw, ih;

    void prepare(int[] px, int w, int h) {
        iw = w;
        ih = h;
        int n = (w + 1) * (h + 1);
        if (iR.length != n) {
            iR = new int[n];
            iG = new int[n];
            iB = new int[n];
        }
        for (int y = 0; y < h; y++) {
            int rr = 0, gg = 0, bb = 0;
            int row = (y + 1) * (w + 1), up = y * (w + 1);
            for (int x = 0; x < w; x++) {
                int p = px[y * w + x];
                rr += (p >> 16) & 255;
                gg += (p >> 8) & 255;
                bb += p & 255;
                iR[row + x + 1] = iR[up + x + 1] + rr;
                iG[row + x + 1] = iG[up + x + 1] + gg;
                iB[row + x + 1] = iB[up + x + 1] + bb;
            }
        }
    }

    private long box(int[] a, int xa, int ya, int xb, int yb) {
        int w1 = iw + 1;
        return (long) a[yb * w1 + xb] - a[ya * w1 + xb] - a[yb * w1 + xa] + a[ya * w1 + xa];
    }

    Cell analyse(int[] px, int w, int h, int r, int c) {
        float s = fs / 8f;
        float x0 = fx + c * s, y0 = fy + r * s;
        float step = s / G;
        float[][] rgb = new float[G * G][3];
        for (int gy = 0; gy < G; gy++) {
            for (int gx = 0; gx < G; gx++) {
                int xa = Math.min(iw - 1, Math.max(0, Math.round(x0 + gx * step)));
                int xb = Math.min(iw, Math.max(Math.round(x0 + gx * step) + 1, Math.round(x0 + (gx + 1) * step)));
                int ya = Math.min(ih - 1, Math.max(0, Math.round(y0 + gy * step)));
                int yb = Math.min(ih, Math.max(Math.round(y0 + gy * step) + 1, Math.round(y0 + (gy + 1) * step)));
                int n = (xb - xa) * (yb - ya);
                long sr = 0, sg = 0, sb = 0;
                if (n > 0) {
                    sr = box(iR, xa, ya, xb, yb);
                    sg = box(iG, xa, ya, xb, yb);
                    sb = box(iB, xa, ya, xb, yb);
                }
                float[] v = rgb[gy * G + gx];
                if (n > 0) {
                    v[0] = sr / (float) n;
                    v[1] = sg / (float) n;
                    v[2] = sb / (float) n;
                }
            }
        }
        // background colour = median of the outer ring
        float[][] ring = new float[3][4 * G - 4];
        int k = 0;
        for (int gy = 0; gy < G; gy++) {
            for (int gx = 0; gx < G; gx++) {
                if (gy == 0 || gy == G - 1 || gx == 0 || gx == G - 1) {
                    for (int ch = 0; ch < 3; ch++) ring[ch][k] = rgb[gy * G + gx][ch];
                    k++;
                }
            }
        }
        float[] bg = new float[3];
        for (int ch = 0; ch < 3; ch++) {
            Arrays.sort(ring[ch]);
            bg[ch] = ring[ch][ring[ch].length / 2];
        }
        Cell cell = new Cell();
        int pure = 0;
        for (int gy = 0; gy < G; gy++) {
            for (int gx = 0; gx < G; gx++) {
                if (gy == 0 || gy == G - 1 || gx == 0 || gx == G - 1) {
                    float[] v = rgb[gy * G + gx];
                    float d = Math.abs(v[0] - bg[0]) + Math.abs(v[1] - bg[1]) + Math.abs(v[2] - bg[2]);
                    if (d <= DIFF_T) pure++;
                }
            }
        }
        cell.purity = pure / (float) (4 * G - 4);
        int fg = 0;
        double lum = 0;
        for (int gy = 1; gy < G - 1; gy++) {
            for (int gx = 1; gx < G - 1; gx++) {
                float[] v = rgb[gy * G + gx];
                float d = Math.abs(v[0] - bg[0]) + Math.abs(v[1] - bg[1]) + Math.abs(v[2] - bg[2]);
                float sat = Math.max(v[0], Math.max(v[1], v[2])) - Math.min(v[0], Math.min(v[1], v[2]));
                if (d > DIFF_T && sat < SAT_T) {
                    cell.mask[gy * G + gx] = 1;
                    fg++;
                    lum += 0.299 * v[0] + 0.587 * v[1] + 0.114 * v[2];
                }
            }
        }
        cell.frac = fg / (float) ((G - 2) * (G - 2));
        cell.lum = fg == 0 ? 0 : (float) (lum / fg);
        return cell;
    }

    /** Smallest Hamming distance between two masks over shifts of up to one grid step. */
    private static int distance(byte[] a, byte[] b) {
        int best = Integer.MAX_VALUE;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                int d = 0;
                for (int y = 0; y < G; y++) {
                    int yy = y + dy;
                    for (int x = 0; x < G; x++) {
                        int xx = x + dx;
                        int bv = (yy < 0 || yy >= G || xx < 0 || xx >= G) ? 0 : b[yy * G + xx];
                        if (a[y * G + x] != bv) d++;
                    }
                    if (d >= best) break;
                }
                if (d < best) best = d;
            }
        }
        return best;
    }

    // ---------- square <-> cell ----------

    int squareOf(int row, int col) {
        int file = whiteAtBottom ? col : 7 - col;
        int rank = whiteAtBottom ? 7 - row : row;
        return rank * 8 + file;
    }

    int rowOf(int sq) {
        int rank = sq / 8;
        return whiteAtBottom ? 7 - rank : rank;
    }

    int colOf(int sq) {
        int file = sq % 8;
        return whiteAtBottom ? file : 7 - file;
    }

    /** Pixel centre of a square on the screenshot. */
    float[] centre(int sq) {
        float s = fs / 8f;
        return new float[]{fx + (colOf(sq) + 0.5f) * s, fy + (rowOf(sq) + 0.5f) * s};
    }

    // ---------- learning ----------

    /** Score of how well the frame fits a starting position: gap between thinnest piece and fullest empty square. */
    float fitScore(int[] px, int w, int h) {
        float minOcc = 1, maxEmpty = 0, pur = 0;
        for (int r = 0; r < 8; r++) {
            boolean full = r < 2 || r > 5;
            for (int c = 0; c < 8; c++) {
                Cell cl = analyse(px, w, h, r, c);
                float f = cl.frac;
                pur += cl.purity;
                if (full) minOcc = Math.min(minOcc, f);
                else maxEmpty = Math.max(maxEmpty, f);
            }
        }
        if (purityOnly) return pur / 64f;
        return minOcc - maxEmpty + pur / 64f;
    }

    /** Nudges the frame a little (position and size) to the place where the starting position fits best. */
    private void align(int[] px, int w, int h) {
        float cell = fs / 8f;
        nx = fx;
        ny = fy;
        ns = fs;
        search(px, w, h, cell / 24f, 3, 0.0125f, 2);
        search(px, w, h, cell / 72f, 3, 0.004f, 2);
        fx = nx;
        fy = ny;
        fs = ns;
    }

    private void search(int[] px, int w, int h, float st, int pr, float scStep, int sr) {
        float bx = nx, by = ny, bs = ns, best = -9;
        for (int is = -sr; is <= sr; is++) {
            for (int iy = -pr; iy <= pr; iy++) {
                for (int ix = -pr; ix <= pr; ix++) {
                    fs = bs * (1f + is * scStep);
                    fx = bx + ix * st - (fs - bs) / 2f;
                    fy = by + iy * st - (fs - bs) / 2f;
                    float sco = fitScore(px, w, h) - 0.003f * (Math.abs(ix) + Math.abs(iy) + Math.abs(is));
                    if (sco > best) {
                        best = sco;
                        nx = fx;
                        ny = fy;
                        ns = fs;
                    }
                }
            }
        }
    }

    private float nx, ny, ns;
    private boolean purityOnly;

    /**
     * Mid-game start: the piece shapes are already learned, so only the frame and the board orientation are found.
     * Returns null if OK, else a message.
     */
    String adopt(int[] px, int w, int h) {
        if (!learned) return "Сначала один раз выучи фигуры на начальной позиции";
        prepare(px, w, h);
        purityOnly = true;
        try {
            align(px, w, h);
        } finally {
            purityOnly = false;
        }
        // fine tuning: the frame that leaves the fewest unrecognised squares
        float bx = fx, by = fy, bs = fs;
        int bestU = Integer.MAX_VALUE;
        float rx = bx, ry = by, rs = bs;
        whiteAtBottom = true;
        for (int is = -2; is <= 2; is++) {
            for (int iy = -3; iy <= 3; iy++) {
                for (int ix = -3; ix <= 3; ix++) {
                    float s2 = bs * (1f + is * 0.002f);
                    fs = s2;
                    fx = bx + ix * 1.2f - (s2 - bs) / 2f;
                    fy = by + iy * 1.2f - (s2 - bs) / 2f;
                    read(px, w, h);
                    int u = unknown * 100 + Math.abs(ix) + Math.abs(iy) + Math.abs(is);
                    if (u < bestU) {
                        bestU = u;
                        rx = fx;
                        ry = fy;
                        rs = fs;
                    }
                }
            }
        }
        fx = rx;
        fy = ry;
        fs = rs;
        long bestScore = Long.MAX_VALUE;
        boolean bestWb = true;
        int bestUnknown = 99;
        for (int o = 0; o < 2; o++) {
            whiteAtBottom = o == 0;
            char[] b = read(px, w, h);
            if (unknown > 0) {
                if (unknown < bestUnknown) bestUnknown = unknown;
                if (bestUnknown < 99 && unknown > bestUnknown) continue;
            }
            // pawns can never stand on the first or last rank; white pawns normally sit nearer to White's side
            long pen = 0;
            for (int sq = 0; sq < 64; sq++) {
                if (b[sq] == 'P') pen += (sq / 8 == 0 || sq / 8 == 7) ? 1000 : sq / 8;
                if (b[sq] == 'p') pen += (sq / 8 == 0 || sq / 8 == 7) ? 1000 : 7 - sq / 8;
            }
            // the orientation with the penalty lower is the right one
            long sc = pen + (long) unknown * 100000;
            if (sc < bestScore) {
                bestScore = sc;
                bestWb = whiteAtBottom;
            }
        }
        whiteAtBottom = bestWb;
        read(px, w, h);
        if (unknown > 0) {
            return "Не узнал " + unknown + " фигур. Поставь рамку точнее или выучи фигуры на начальной позиции";
        }
        boolean wk = false, bk = false;
        for (char ch : read(px, w, h)) {
            if (ch == 'K') wk = true;
            if (ch == 'k') bk = true;
        }
        if (!wk || !bk) return "Не вижу королей на доске (" + diag(px, w, h) + ")";
        return null;
    }

    /** Debug text: largest "occupied" fraction among the cells (read() must have been called on this image). */
    String diag(int[] px, int w, int h) {
        float mx = 0;
        for (int r = 0; r < 8; r++) for (int c = 0; c < 8; c++) mx = Math.max(mx, analyse(px, w, h, r, c).frac);
        long sum = 0;
        int n = 0;
        for (int i = 0; i < px.length; i += 97) {
            sum += ((px[i] >> 16) & 255) + ((px[i] >> 8) & 255) + (px[i] & 255);
            n++;
        }
        return String.format(java.util.Locale.US, "рамка %.0f,%.0f,%.0f; кадр %dx%d; порог %.2f; макс %.2f; яркость %d",
                fx, fy, fs, w, h, emptyThr, mx, n == 0 ? 0 : (int) (sum / n / 3));
    }

    /** Style of the board found by the last detectBoard call: 0 = chess.com (wood), 1 = Roblox (blue). */
    static int lastStyle;

    /** Finds the board on a full screenshot by its square colours. Returns {x, y, side} or null. */
    static float[] detectBoard(int[] px, int w, int h) {
        float[] wood = detectStyle(px, w, h, 0);
        float[] blue = detectStyle(px, w, h, 1);
        if (wood == null && blue == null) return null;
        if (blue == null || (wood != null && wood[2] >= blue[2])) {
            lastStyle = 0;
            return wood;
        }
        lastStyle = 1;
        return blue;
    }

    private static float[] detectStyle(int[] px, int w, int h, int style) {
        int[] col = new int[w], row = new int[h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int p = px[y * w + x];
                int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                boolean hit;
                if (style == 0) {
                    hit = r - b >= 40 && r >= g && g >= b && r > 110;
                } else {
                    boolean dark = r > 55 && r < 95 && b - r > 30 && b - r < 65 && g > r && g < r + 30;
                    boolean light = r > 185 && b - r >= 6 && b - r <= 30 && g >= r;
                    hit = dark || light;
                }
                if (hit) {
                    col[x]++;
                    row[y]++;
                }
            }
        }
        int[] xs = longestRun(col);
        int[] ys = longestRun(row);
        if (xs == null || ys == null) return null;
        float bw = xs[1] - xs[0] + 1, bh = ys[1] - ys[0] + 1;
        if (bw < 200 || bh < 200 || Math.abs(bw - bh) > 0.08f * Math.max(bw, bh)) return null;
        float side = (bw + bh) / 2f;
        return new float[]{(xs[0] + xs[1] + 1) / 2f - side / 2f, (ys[0] + ys[1] + 1) / 2f - side / 2f, side};
    }

    private static int[] longestRun(int[] cnt) {
        int max = 0;
        for (int v : cnt) max = Math.max(max, v);
        if (max == 0) return null;
        int thr = (int) (max * 0.3f);
        int bestA = -1, bestB = -1, a = -1;
        for (int i = 0; i <= cnt.length; i++) {
            boolean on = i < cnt.length && cnt[i] >= thr;
            if (on && a < 0) a = i;
            if (!on && a >= 0) {
                if (bestA < 0 || i - 1 - a > bestB - bestA) {
                    bestA = a;
                    bestB = i - 1;
                }
                a = -1;
            }
        }
        return bestA < 0 ? null : new int[]{bestA, bestB};
    }

    /** Learns piece shapes from a screenshot of the starting position. Returns null if OK, else a message. */
    String learn(int[] px, int w, int h) {
        prepare(px, w, h);
        align(px, w, h);
        Cell[][] cells = new Cell[8][8];
        float minOcc = 1, maxEmpty = 0;
        for (int r = 0; r < 8; r++) {
            for (int c = 0; c < 8; c++) {
                cells[r][c] = analyse(px, w, h, r, c);
                if (r < 2 || r > 5) minOcc = Math.min(minOcc, cells[r][c].frac);
                else maxEmpty = Math.max(maxEmpty, cells[r][c].frac);
            }
        }
        if (minOcc <= maxEmpty * 1.15f + 0.01f) {
            return String.format(java.util.Locale.US,
                    "Это не начальная позиция или рамка далеко от доски (%.2f / %.2f)", minOcc, maxEmpty);
        }
        emptyThr = (minOcc + maxEmpty) / 2f;
        double top = 0, bottom = 0;
        for (int c = 0; c < 8; c++) {
            top += cells[0][c].lum + cells[1][c].lum;
            bottom += cells[6][c].lum + cells[7][c].lum;
        }
        whiteAtBottom = bottom > top;
        if (Math.abs(bottom - top) / 32.0 < 25) return "Не вижу разницы между белыми и чёрными фигурами";
        for (ArrayList<byte[]> l : samples) l.clear();
        double sumW = 0, sumB = 0;
        for (int c = 0; c < 8; c++) {
            sumW += whiteAtBottom ? cells[6][c].lum + cells[7][c].lum : cells[0][c].lum + cells[1][c].lum;
            sumB += whiteAtBottom ? cells[0][c].lum + cells[1][c].lum : cells[6][c].lum + cells[7][c].lum;
        }
        lumThr = (float) ((sumW + sumB) / 32.0);
        for (int r = 0; r < 8; r++) {
            for (int c = 0; c < 8; c++) {
                if (cells[r][c].frac < emptyThr) continue;
                int sq = squareOf(r, c);
                char p = START_RANKS[sq / 8].charAt(sq % 8);
                int cls = PIECES.indexOf(p);
                samples[cls].add(cells[r][c].mask);
            }
        }
        learned = true;
        return null;
    }

    // ---------- reading ----------

    /** Reads the position; returns 64 chars ('.' = empty) or null if not learned. */
    char[] read(int[] px, int w, int h) {
        if (!learned) return null;
        prepare(px, w, h);
        char[] out = new char[64];
        unknown = 0;
        int limit = Math.round(MAX_DIST * (G - 2) * (G - 2));
        for (int r = 0; r < 8; r++) {
            for (int c = 0; c < 8; c++) {
                int sq = squareOf(r, c);
                Cell cell = analyse(px, w, h, r, c);
                if (cell.frac < emptyThr) {
                    out[sq] = '.';
                    continue;
                }
                int best = Integer.MAX_VALUE, bestCls = -1;
                int from = cell.lum > lumThr ? 0 : 6;
                for (int cls = from; cls < from + 6; cls++) {
                    for (byte[] t : samples[cls]) {
                        int d = distance(cell.mask, t);
                        if (d < best) {
                            best = d;
                            bestCls = cls;
                        }
                    }
                }
                if (bestCls < 0 || best > limit) {
                    out[sq] = '?';
                    unknown++;
                } else {
                    out[sq] = PIECES.charAt(bestCls);
                }
            }
        }
        return out;
    }

    // ---------- persistence ----------

    String save() {
        StringBuilder sb = new StringBuilder();
        sb.append(whiteAtBottom ? '1' : '0').append(',').append(lumThr).append(',').append(emptyThr);
        for (int cls = 0; cls < 12; cls++) {
            for (byte[] m : samples[cls]) {
                sb.append(';').append(cls).append(':');
                for (int i = 0; i < m.length; i += 4) {
                    int v = m[i] | (m[i + 1] << 1) | (m[i + 2] << 2) | (m[i + 3] << 3);
                    sb.append(Character.forDigit(v, 16));
                }
            }
        }
        return sb.toString();
    }

    boolean load(String s) {
        try {
            String[] parts = s.split(";");
            String[] head = parts[0].split(",");
            whiteAtBottom = head[0].equals("1");
            lumThr = Float.parseFloat(head[1]);
            if (head.length > 2) emptyThr = Float.parseFloat(head[2]);
            for (ArrayList<byte[]> l : samples) l.clear();
            for (int i = 1; i < parts.length; i++) {
                String[] kv = parts[i].split(":");
                int cls = Integer.parseInt(kv[0]);
                byte[] m = new byte[G * G];
                for (int j = 0; j < kv[1].length(); j++) {
                    int v = Character.digit(kv[1].charAt(j), 16);
                    for (int b = 0; b < 4; b++) m[j * 4 + b] = (byte) ((v >> b) & 1);
                }
                samples[cls].add(m);
            }
            learned = true;
            return true;
        } catch (RuntimeException e) {
            learned = false;
            return false;
        }
    }
}
