package de.mdua.ui;

/** Formats readable line changes while bounding memory for large POMs. */
final class PomDiff {
    private static final long MAX_CELLS = 1_000_000;

    private PomDiff() {}

    static String between(String original, String replacement) {
        var old = original.lines().toList();
        var next = replacement.lines().toList();
        int start = 0;
        while (start < old.size() && start < next.size() && old.get(start).equals(next.get(start))) {
            start++;
        }
        int oldEnd = old.size();
        int newEnd = next.size();
        while (oldEnd > start && newEnd > start && old.get(oldEnd - 1).equals(next.get(newEnd - 1))) {
            oldEnd--;
            newEnd--;
        }
        var diff = new StringBuilder("@@ ").append(start + 1).append(" @@\n");
        if (start > 0) {
            line(diff, ' ', old.get(start - 1));
        }
        if ((oldEnd - start + 1L) * (newEnd - start + 1L) > MAX_CELLS) {
            old.subList(start, oldEnd).forEach(value -> line(diff, '-', value));
            next.subList(start, newEnd).forEach(value -> line(diff, '+', value));
        } else {
            int[][] common = new int[oldEnd - start + 1][newEnd - start + 1];
            for (int i = oldEnd - 1; i >= start; i--) {
                for (int j = newEnd - 1; j >= start; j--) {
                    common[i - start][j - start] = old.get(i).equals(next.get(j))
                            ? 1 + common[i - start + 1][j - start + 1]
                            : Math.max(common[i - start + 1][j - start], common[i - start][j - start + 1]);
                }
            }
            int i = start;
            int j = start;
            while (i < oldEnd || j < newEnd) {
                if (i < oldEnd && j < newEnd && old.get(i).equals(next.get(j))) {
                    line(diff, ' ', old.get(i++));
                    j++;
                } else if (i < oldEnd && (j == newEnd
                        || common[i - start + 1][j - start] >= common[i - start][j - start + 1])) {
                    line(diff, '-', old.get(i++));
                } else {
                    line(diff, '+', next.get(j++));
                }
            }
        }
        if (oldEnd < old.size()) {
            line(diff, ' ', old.get(oldEnd));
        }
        return diff.toString();
    }

    private static void line(StringBuilder output, char mark, String value) {
        output.append(mark).append(' ').append(value).append('\n');
    }
}
