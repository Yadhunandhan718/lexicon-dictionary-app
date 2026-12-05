package com.yadhu.lexicon;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Read-only access to the bundled dictionary database. */
final class DictionaryRepo {

    private static final String DB_NAME = "dictionary.db";
    /** Bump this whenever assets/dictionary.db is regenerated so installed copies refresh. */
    private static final int DB_VERSION = 1;
    private static final String PREFS = "lexicon";

    /** A word shown in a list, with a one-line preview of its first meaning. */
    static final class Suggestion {
        final String word;
        final String preview;

        Suggestion(String word, String preview) {
            this.word = word;
            this.preview = preview == null ? "" : preview;
        }
    }

    private static DictionaryRepo instance;

    private final SQLiteDatabase db;

    private DictionaryRepo(SQLiteDatabase db) {
        this.db = db;
    }

    /** True when the database has already been copied out of the APK. */
    static boolean isInstalled(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return context.getDatabasePath(DB_NAME).exists()
                && prefs.getInt("db_version", 0) == DB_VERSION;
    }

    /** Opens the database, copying it from the APK assets on first run. Call off the main thread. */
    static synchronized DictionaryRepo open(Context context) throws IOException {
        if (instance != null) return instance;

        File target = context.getDatabasePath(DB_NAME);
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!target.exists() || prefs.getInt("db_version", 0) != DB_VERSION) {
            File dir = target.getParentFile();
            if (dir != null && !dir.exists() && !dir.mkdirs()) {
                throw new IOException("Cannot create database folder");
            }
            File tmp = new File(dir, DB_NAME + ".tmp");
            try (InputStream in = context.getAssets().open(DB_NAME);
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(buffer)) > 0) {
                    out.write(buffer, 0, n);
                }
            }
            if (target.exists() && !target.delete()) {
                throw new IOException("Cannot replace old dictionary");
            }
            if (!tmp.renameTo(target)) {
                throw new IOException("Cannot install dictionary");
            }
            prefs.edit().putInt("db_version", DB_VERSION).commit();
        }
        SQLiteDatabase database = SQLiteDatabase.openDatabase(
                target.getPath(), null, SQLiteDatabase.OPEN_READONLY);
        instance = new DictionaryRepo(database);
        return instance;
    }

    // ------------------------------------------------------------------ queries

    /** Words starting with the given text, most common first. */
    List<Suggestion> suggest(String raw, int limit) {
        String prefix = normalize(raw);
        List<Suggestion> out = new ArrayList<>();
        if (prefix.isEmpty()) return out;
        String sql = "SELECT t.word, (SELECT s.def FROM senses s WHERE s.entry_id = t.id ORDER BY s.id LIMIT 1) "
                + "FROM (SELECT id, word, key, freq FROM entries WHERE key >= ? AND key < ? "
                + "ORDER BY freq DESC, length(key), key LIMIT " + limit + ") t "
                + "ORDER BY t.freq DESC, length(t.key), t.key";
        try (Cursor c = db.rawQuery(sql, new String[]{prefix, prefix + "￿"})) {
            while (c.moveToNext()) {
                out.add(new Suggestion(c.getString(0), c.isNull(1) ? "" : c.getString(1)));
            }
        }
        return out;
    }

    /** Full entry for a word. Understands plurals, verb endings and irregular forms ("ran" finds "run"). */
    Entry lookup(String raw) {
        String q = normalize(raw);
        if (q.isEmpty()) return null;

        Entry e = load(q);
        if (e != null) return e;

        String lemma = scalar("SELECT lemma FROM forms WHERE form = ?", q);
        if (lemma != null) {
            e = load(lemma);
            if (e != null) return e;
        }

        List<String> candidates = stems(q);
        if (candidates.isEmpty()) return null;
        StringBuilder marks = new StringBuilder();
        String[] args = new String[candidates.size()];
        for (int i = 0; i < args.length; i++) {
            marks.append(i == 0 ? "?" : ",?");
            args[i] = candidates.get(i);
        }
        String best = scalar("SELECT key FROM entries WHERE key IN (" + marks
                + ") ORDER BY freq DESC LIMIT 1", args);
        return best == null ? null : load(best);
    }

    /** Close spellings for a word that has no entry ("Did you mean"). */
    List<String> similar(String raw, int max) {
        String q = normalize(raw);
        List<String> result = new ArrayList<>();
        if (q.length() < 2) return result;

        final int len = q.length();
        final int limit = len <= 3 ? 1 : 2;
        String first = q.substring(0, 1);
        String sql = "SELECT word, key, freq FROM entries WHERE key >= ? AND key < ? "
                + "AND instr(key, ' ') = 0 AND length(key) BETWEEN "
                + Math.max(1, len - 2) + " AND " + (len + 2);

        List<Object[]> scored = new ArrayList<>(); // {word, distance, freq}
        try (Cursor c = db.rawQuery(sql, new String[]{first, first + "￿"})) {
            while (c.moveToNext()) {
                int d = distance(q, c.getString(1));
                if (d > 0 && d <= limit) {
                    scored.add(new Object[]{c.getString(0), d, c.getInt(2)});
                }
            }
        }
        Collections.sort(scored, (a, b) -> {
            int da = (Integer) a[1];
            int dbb = (Integer) b[1];
            if (da != dbb) return Integer.compare(da, dbb);
            return Integer.compare((Integer) b[2], (Integer) a[2]);
        });
        for (int i = 0; i < scored.size() && i < max; i++) {
            result.add((String) scored.get(i)[0]);
        }
        return result;
    }

    /** A moderately uncommon, pronounceable word, the same all day for a given day number. */
    Suggestion wordOfTheDay(long dayNumber) {
        // Plain, lower-case words of middling frequency that have at least one example sentence.
        String where = "freq BETWEEN 270 AND 370 AND ipa IS NOT NULL AND word = key AND length(key) >= 6 "
                + "AND key NOT LIKE '%ing' AND key NOT LIKE '%ed' AND key NOT LIKE '%s' "
                + "AND EXISTS (SELECT 1 FROM senses s WHERE s.entry_id = entries.id "
                + "AND s.ex IS NOT NULL AND s.def NOT LIKE '%(%')";
        String countText = scalar("SELECT COUNT(*) FROM entries WHERE " + where);
        int count = countText == null ? 0 : Integer.parseInt(countText);
        if (count == 0) return null;
        long offset = (dayNumber * 2654435761L) % count;
        String sql = "SELECT word, (SELECT def FROM senses WHERE entry_id = entries.id ORDER BY id LIMIT 1) "
                + "FROM entries WHERE " + where + " ORDER BY id LIMIT 1 OFFSET " + offset;
        try (Cursor c = db.rawQuery(sql, null)) {
            if (c.moveToFirst()) {
                return new Suggestion(c.getString(0), c.isNull(1) ? "" : c.getString(1));
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ helpers

    private Entry load(String key) {
        Entry entry = new Entry();
        long id;
        try (Cursor c = db.rawQuery("SELECT id, word, ipa FROM entries WHERE key = ?", new String[]{key})) {
            if (!c.moveToFirst()) return null;
            id = c.getLong(0);
            entry.word = c.getString(1);
            entry.ipa = c.isNull(2) ? null : c.getString(2);
        }
        try (Cursor c = db.rawQuery(
                "SELECT pos, def, ex, syn FROM senses WHERE entry_id = ? ORDER BY id",
                new String[]{String.valueOf(id)})) {
            while (c.moveToNext()) {
                Entry.Sense s = new Entry.Sense();
                s.pos = c.getString(0);
                s.definition = c.getString(1);
                if (!c.isNull(2)) {
                    for (String ex : c.getString(2).split("\n")) {
                        if (!ex.isEmpty()) s.examples.add(ex);
                    }
                }
                if (!c.isNull(3)) {
                    for (String syn : c.getString(3).split(", ")) {
                        if (!syn.isEmpty()) s.synonyms.add(syn);
                    }
                }
                entry.senses.add(s);
            }
        }
        return entry;
    }

    private String scalar(String sql, String... args) {
        try (Cursor c = db.rawQuery(sql, args)) {
            return c.moveToFirst() && !c.isNull(0) ? c.getString(0) : null;
        }
    }

    static String normalize(String raw) {
        if (raw == null) return "";
        return raw.replace('’', '\'')
                .trim()
                .toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ");
    }

    /** Possible base forms of an inflected word, following WordNet's morphology rules. */
    private static List<String> stems(String w) {
        Set<String> out = new LinkedHashSet<>();
        int n = w.length();
        if (n > 3 && w.endsWith("'s")) out.add(w.substring(0, n - 2));
        if (n > 3 && w.endsWith("ies")) out.add(w.substring(0, n - 3) + "y");
        if (n > 3 && w.endsWith("ied")) out.add(w.substring(0, n - 3) + "y");
        if (n > 3 && w.endsWith("ves")) {
            out.add(w.substring(0, n - 3) + "f");
            out.add(w.substring(0, n - 3) + "fe");
        }
        if (n > 3 && w.endsWith("men")) out.add(w.substring(0, n - 3) + "man");
        if (n > 3 && w.endsWith("es")) out.add(w.substring(0, n - 2));
        if (n > 2 && w.endsWith("s") && !w.endsWith("ss")) out.add(w.substring(0, n - 1));
        if (n > 4 && w.endsWith("ing")) addStem(out, w.substring(0, n - 3));
        if (n > 3 && w.endsWith("ed")) addStem(out, w.substring(0, n - 2));
        if (n > 3 && w.endsWith("er")) addStem(out, w.substring(0, n - 2));
        if (n > 4 && w.endsWith("est")) addStem(out, w.substring(0, n - 3));
        if (n > 4 && w.endsWith("ier")) out.add(w.substring(0, n - 3) + "y");
        if (n > 5 && w.endsWith("iest")) out.add(w.substring(0, n - 4) + "y");
        if (n > 4 && w.endsWith("ly")) {
            out.add(w.substring(0, n - 2));
            if (w.endsWith("ily")) out.add(w.substring(0, n - 3) + "y");
        }
        out.remove(w);
        return new ArrayList<>(out);
    }

    private static void addStem(Set<String> out, String base) {
        out.add(base);
        out.add(base + "e");
        int m = base.length();
        if (m >= 3 && base.charAt(m - 1) == base.charAt(m - 2)
                && "aeiou".indexOf(base.charAt(m - 1)) < 0) {
            out.add(base.substring(0, m - 1)); // stopped -> stopp -> stop
        }
    }

    /** Edit distance where swapping two neighbouring letters counts as one change. */
    static int distance(String a, String b) {
        int n = a.length();
        int m = b.length();
        int[][] d = new int[n + 1][m + 1];
        for (int i = 0; i <= n; i++) d[i][0] = i;
        for (int j = 0; j <= m; j++) d[0][j] = j;
        for (int i = 1; i <= n; i++) {
            for (int j = 1; j <= m; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                int v = Math.min(Math.min(d[i - 1][j] + 1, d[i][j - 1] + 1), d[i - 1][j - 1] + cost);
                if (i > 1 && j > 1 && a.charAt(i - 1) == b.charAt(j - 2)
                        && a.charAt(i - 2) == b.charAt(j - 1)) {
                    v = Math.min(v, d[i - 2][j - 2] + 1);
                }
                d[i][j] = v;
            }
        }
        return d[n][m];
    }
}
