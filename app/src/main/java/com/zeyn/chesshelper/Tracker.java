package com.zeyn.chesshelper;

/** Follows the game between screenshots: whose move it is, castling rights, en passant. */
final class Tracker {
    char[] last;
    int lastMover = -1;          // colour that moved last: 0 white, 1 black, -1 unknown
    boolean sawStart;            // the starting position was seen, so castling rights can be tracked
    boolean wKm, bKm, rA1, rH1, rA8, rH8;   // "has moved" flags
    int epSquare = -1;

    static char[] startBoard() {
        char[] b = new char[64];
        for (int r = 0; r < 8; r++) for (int f = 0; f < 8; f++) b[r * 8 + f] = Recognizer.START_RANKS[r].charAt(f);
        return b;
    }

    static boolean isWhite(char p) {
        return p >= 'A' && p <= 'Z';
    }

    /** Feed a new stable reading. Returns true when the position changed. */
    boolean observe(char[] b) {
        if (last != null && java.util.Arrays.equals(last, b)) return false;
        char[] prev = last;
        last = b.clone();
        epSquare = -1;
        if (java.util.Arrays.equals(b, startBoard())) {
            wKm = bKm = rA1 = rH1 = rA8 = rH8 = false;
            sawStart = true;
            lastMover = 1;   // white to move
            return true;
        }
        if (prev == null) {
            lastMover = -1;
            return true;
        }
        int white = 0, black = 0;
        for (int i = 0; i < 64; i++) {
            if (b[i] != '.' && b[i] != prev[i] && b[i] != '?') {
                if (isWhite(b[i])) white++;
                else black++;
            }
        }
        if (white > 0 && black == 0) lastMover = 0;
        else if (black > 0 && white == 0) lastMover = 1;
        else lastMover = -1;
        if (b[4] != 'K') wKm = true;
        if (b[60] != 'k') bKm = true;
        if (b[0] != 'R') rA1 = true;
        if (b[7] != 'R') rH1 = true;
        if (b[56] != 'r') rA8 = true;
        if (b[63] != 'r') rH8 = true;
        // en passant: a pawn just made a double step
        for (int f = 0; f < 8; f++) {
            if (prev[8 + f] == 'P' && b[8 + f] == '.' && b[24 + f] == 'P' && prev[24 + f] == '.' && lastMover == 0) {
                if ((f > 0 && b[24 + f - 1] == 'p') || (f < 7 && b[24 + f + 1] == 'p')) epSquare = 16 + f;
            }
            if (prev[48 + f] == 'p' && b[48 + f] == '.' && b[32 + f] == 'p' && prev[32 + f] == '.' && lastMover == 1) {
                if ((f > 0 && b[32 + f - 1] == 'P') || (f < 7 && b[32 + f + 1] == 'P')) epSquare = 40 + f;
            }
        }
        return true;
    }

    /** Side to move: 0 white, 1 black. Falls back to the given colour when unknown. */
    int sideToMove(int fallback) {
        return lastMover < 0 ? fallback : 1 - lastMover;
    }

    /** Builds a FEN, or returns null with the reason in err[0] if the position is not valid. */
    String fen(char[] b, int side, String[] err) {
        int wk = 0, bk = 0;
        for (int i = 0; i < 64; i++) {
            if (b[i] == '?') {
                err[0] = "Есть нераспознанные фигуры";
                return null;
            }
            if (b[i] == 'K') wk++;
            if (b[i] == 'k') bk++;
            if ((b[i] == 'P' || b[i] == 'p') && (i < 8 || i >= 56)) {
                err[0] = "Пешка на крайней горизонтали, позиция прочитана неверно";
                return null;
            }
        }
        if (wk != 1 || bk != 1) {
            err[0] = "Король не найден: белых " + wk + ", чёрных " + bk + ". Позиция: " + flat(b);
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int r = 7; r >= 0; r--) {
            int empty = 0;
            for (int f = 0; f < 8; f++) {
                char p = b[r * 8 + f];
                if (p == '.') {
                    empty++;
                } else {
                    if (empty > 0) sb.append(empty);
                    empty = 0;
                    sb.append(p);
                }
            }
            if (empty > 0) sb.append(empty);
            if (r > 0) sb.append('/');
        }
        sb.append(side == 0 ? " w " : " b ");
        String cast = "";
        if (sawStart) {
            if (!wKm && !rH1 && b[4] == 'K' && b[7] == 'R') cast += "K";
            if (!wKm && !rA1 && b[4] == 'K' && b[0] == 'R') cast += "Q";
            if (!bKm && !rH8 && b[60] == 'k' && b[63] == 'r') cast += "k";
            if (!bKm && !rA8 && b[60] == 'k' && b[56] == 'r') cast += "q";
        }
        sb.append(cast.isEmpty() ? "-" : cast);
        sb.append(' ');
        if (epSquare >= 0 && ((side == 1 && epSquare < 24) || (side == 0 && epSquare > 32))) {
            sb.append((char) ('a' + epSquare % 8)).append(epSquare / 8 + 1);
        } else {
            sb.append('-');
        }
        sb.append(" 0 1");
        return sb.toString();
    }

    private static String flat(char[] b) {
        StringBuilder sb = new StringBuilder();
        for (int r = 7; r >= 0; r--) {
            for (int f = 0; f < 8; f++) sb.append(b[r * 8 + f]);
            if (r > 0) sb.append('/');
        }
        return sb.toString();
    }

    static int squareFromName(String s) {
        return (s.charAt(1) - '1') * 8 + (s.charAt(0) - 'a');
    }
}
