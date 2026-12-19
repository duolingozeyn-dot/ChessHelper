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
    static final int DIFF_T = 40;            // colour distance that makes a pixel "piece"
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

    private static final class Cell {
        byte[] mask = new byte[G * G];
        float frac;
        float lum;
    }

    private Cell analyse(int[] px, int w, int h, int r, int c) {
        float s = fs / 8f;
        float x0 = fx + c * s, y0 = fy + r * s;
        float step = s / G;
        float[][] rgb = new float[G * G][3];
        for (int gy = 0; gy < G; gy++) {
            for (int gx = 0; gx < G; gx++) {
                int xa = Math.round(x0 + gx * step), xb = Math.max(xa + 1, Math.round(x0 + (gx + 1) * step));
                int ya = Math.round(y0 + gy * step), yb = Math.max(ya + 1, Math.round(y0 + (gy + 1) * step));
                long sr = 0, sg = 0, sb = 0;
                int n = 0;
                for (int y = ya; y < yb; y++) {
                    if (y < 0 || y >= h) continue;
                    for (int x = xa; x < xb; x++) {
                        if (x < 0 || x >= w) continue;
                        int p = px[y * w + x];
                        sr += (p >> 16) & 255;
                        sg += (p >> 8) & 255;
                        sb += p & 255;
                        n++;
                    }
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
        int fg = 0;
        double lum = 0;
        for (int gy = 1; gy < G - 1; gy++) {
            for (int gx = 1; gx < G - 1; gx++) {
                float[] v = rgb[gy * G + gx];
                float d = Math.abs(v[0] - bg[0]) + Math.abs(v[1] - bg[1]) + Math.abs(v[2] - bg[2]);
                if (d > DIFF_T) {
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

    /** Learns piece shapes from a screenshot of the starting position. Returns null if OK, else a message. */
    String learn(int[] px, int w, int h) {
        Cell[][] cells = new Cell[8][8];
        for (int r = 0; r < 8; r++) for (int c = 0; c < 8; c++) cells[r][c] = analyse(px, w, h, r, c);
        for (int r = 0; r < 8; r++) {
            boolean full = r < 2 || r > 5;
            for (int c = 0; c < 8; c++) {
                boolean occ = cells[r][c].frac >= EMPTY_FRAC;
                if (occ != full) {
                    return "Это не начальная позиция или рамка стоит неточно";
                }
            }
        }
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
                if (cells[r][c].frac < EMPTY_FRAC) continue;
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
        char[] out = new char[64];
        unknown = 0;
        int limit = Math.round(MAX_DIST * (G - 2) * (G - 2));
        for (int r = 0; r < 8; r++) {
            for (int c = 0; c < 8; c++) {
                int sq = squareOf(r, c);
                Cell cell = analyse(px, w, h, r, c);
                if (cell.frac < EMPTY_FRAC) {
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
        sb.append(whiteAtBottom ? '1' : '0').append(',').append(lumThr);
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
