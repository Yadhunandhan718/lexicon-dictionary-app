package com.yadhu.lexicon;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MAX_HISTORY = 12;

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SuggestionAdapter adapter = new SuggestionAdapter();

    /** Incremented for every search so late answers from older searches are ignored. */
    private int seq = 0;

    private DictionaryRepo repo;
    private DictionaryRepo.Suggestion wordOfDay;
    private String pendingWord;
    private boolean pendingSave;
    private String currentWord;
    private boolean silent;

    private TextToSpeech tts;
    private boolean ttsReady;
    private SharedPreferences prefs;

    private Typeface serifBold;
    private Typeface serifItalic;
    private Typeface sans;
    private Typeface sansSemi;
    private int cInk;
    private int cMuted;
    private int cAccent;

    private EditText input;
    private ImageButton clearButton;
    private ScrollView homeScroll;
    private ScrollView resultScroll;
    private LinearLayout homeContent;
    private LinearLayout resultContent;
    private ListView suggestList;
    private TextView status;

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences("lexicon", MODE_PRIVATE);

        serifBold = getResources().getFont(R.font.playfair_bold);
        serifItalic = getResources().getFont(R.font.playfair_italic);
        sans = getResources().getFont(R.font.inter_regular);
        sansSemi = getResources().getFont(R.font.inter_semibold);
        cInk = getColor(R.color.ink);
        cMuted = getColor(R.color.muted);
        cAccent = getColor(R.color.accent);

        input = findViewById(R.id.input);
        clearButton = findViewById(R.id.clear);
        homeScroll = findViewById(R.id.homeScroll);
        resultScroll = findViewById(R.id.resultScroll);
        homeContent = findViewById(R.id.homeContent);
        resultContent = findViewById(R.id.resultContent);
        suggestList = findViewById(R.id.suggestList);
        status = findViewById(R.id.status);

        suggestList.setAdapter(adapter);
        wireUp();

        tts = new TextToSpeech(this, result -> {
            if (result == TextToSpeech.SUCCESS) {
                int r = tts.setLanguage(Locale.US);
                ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED;
            }
        });

        if (state != null && state.getString("word") != null) {
            pendingWord = state.getString("word");
            pendingSave = false;
        } else {
            handleIntent(getIntent());
        }
        boot();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (resultScroll.getVisibility() == View.VISIBLE && currentWord != null) {
            out.putString("word", currentWord);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (tts != null) tts.shutdown();
        io.shutdown();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (homeScroll.getVisibility() != View.VISIBLE && status.getVisibility() != View.VISIBLE) {
            goHome();
        } else {
            super.onBackPressed();
        }
    }

    // ------------------------------------------------------------------ setup

    private void wireUp() {
        findViewById(R.id.title).setOnClickListener(v -> goHome());

        clearButton.setOnClickListener(v -> {
            setInput("");
            showHomeView();
            input.requestFocus();
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null) imm.showSoftInput(input, 0);
        });

        input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (!silent) onQuery(s.toString());
            }
        });

        input.setOnEditorActionListener((v, actionId, event) -> {
            boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN;
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE || enter) {
                submit();
                return true;
            }
            return false;
        });

        suggestList.setOnItemClickListener((parent, view, position, id) ->
                open(adapter.getItem(position).word));
    }

    /** Opens the database in the background (copying it on the very first run). */
    private void boot() {
        final Context app = getApplicationContext();
        if (!DictionaryRepo.isInstalled(app)) {
            showStatus(getString(R.string.preparing));
        }
        bg(() -> {
            try {
                DictionaryRepo r = DictionaryRepo.open(app);
                DictionaryRepo.Suggestion w = r.wordOfTheDay(LocalDate.now().toEpochDay());
                ui.post(() -> onReady(r, w));
            } catch (Exception e) {
                ui.post(() -> showStatus(getString(R.string.load_failed)));
            }
        });
    }

    private void onReady(DictionaryRepo r, DictionaryRepo.Suggestion w) {
        repo = r;
        wordOfDay = w;
        if (pendingWord != null) {
            String word = pendingWord;
            boolean save = pendingSave;
            pendingWord = null;
            setInput(word);
            lookup(word, save);
        } else {
            showHomeView();
        }
    }

    private void handleIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_PROCESS_TEXT.equals(intent.getAction())) return;
        CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT);
        if (text == null) return;
        String word = text.toString().trim();
        if (word.isEmpty()) return;
        if (repo != null) {
            open(word);
        } else {
            pendingWord = word;
            pendingSave = true;
        }
    }

    // ------------------------------------------------------------------ search flow

    private void onQuery(String text) {
        clearButton.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        if (repo == null) return;
        final String q = text.trim();
        if (q.isEmpty()) {
            showHomeView();
            return;
        }
        final int mine = ++seq;
        bg(() -> {
            List<DictionaryRepo.Suggestion> found = repo.suggest(q, 30);
            ui.post(() -> {
                if (mine != seq) return;
                if (found.isEmpty()) {
                    lookup(q, false);
                } else {
                    adapter.set(found);
                    suggestList.setSelection(0);
                    show(suggestList);
                }
            });
        });
    }

    private void submit() {
        String q = input.getText().toString().trim();
        if (q.isEmpty() || repo == null) return;
        hideKeyboard();
        lookup(q, true);
    }

    private void open(String word) {
        setInput(word);
        hideKeyboard();
        lookup(word, true);
    }

    private void lookup(String q, boolean save) {
        if (repo == null) return;
        final int mine = ++seq;
        bg(() -> {
            Entry entry = repo.lookup(q);
            List<String> similar = entry == null ? repo.similar(q, 6) : null;
            ui.post(() -> {
                if (mine != seq) return;
                if (entry != null) {
                    showEntry(entry);
                    if (save) addHistory(entry.word);
                } else {
                    showNotFound(q, similar);
                }
            });
        });
    }

    private void goHome() {
        setInput("");
        hideKeyboard();
        showHomeView();
    }

    private void bg(Runnable task) {
        try {
            io.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException ignored) {
                    // keep whatever is on screen; a failed query should never crash the app
                }
            });
        } catch (RuntimeException ignored) {
            // executor already shut down (activity is closing)
        }
    }

    // ------------------------------------------------------------------ screens

    private void show(View which) {
        homeScroll.setVisibility(which == homeScroll ? View.VISIBLE : View.GONE);
        suggestList.setVisibility(which == suggestList ? View.VISIBLE : View.GONE);
        resultScroll.setVisibility(which == resultScroll ? View.VISIBLE : View.GONE);
        status.setVisibility(which == status ? View.VISIBLE : View.GONE);
    }

    private void showStatus(String message) {
        status.setText(message);
        show(status);
    }

    private void showHomeView() {
        seq++; // drop any search still in flight
        buildHome();
        show(homeScroll);
    }

    private void buildHome() {
        homeContent.removeAllViews();
        List<String> history = loadHistory();

        if (wordOfDay != null) {
            homeContent.addView(wordOfDayCard(), lp(MATCH, WRAP, 0, 8, 0, 0));
        }

        if (!history.isEmpty()) {
            LinearLayout head = new LinearLayout(this);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.addView(label(getString(R.string.recent), cMuted), new LinearLayout.LayoutParams(0, WRAP, 1f));
            TextView clear = text(getString(R.string.clear_history), sansSemi, 14, cAccent);
            clear.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
            clear.setMinHeight(dp(48));
            clear.setMinWidth(dp(48));
            clear.setOnClickListener(v -> {
                prefs.edit().remove("recent").apply();
                buildHome();
            });
            head.addView(clear, new LinearLayout.LayoutParams(WRAP, WRAP));
            homeContent.addView(head, lp(MATCH, WRAP, 0, 24, 0, 0));

            FlowLayout flow = new FlowLayout(this);
            flow.setGaps(dp(8), dp(8));
            for (String w : history) flow.addView(chip(w));
            homeContent.addView(flow, lp(MATCH, WRAP, 0, 4, 0, 0));
        }

        if (wordOfDay == null && history.isEmpty()) {
            TextView hint = text(getString(R.string.hint_empty), sans, 17, cMuted);
            homeContent.addView(hint, lp(MATCH, WRAP, 0, 24, 0, 0));
        }

        TextView about = text(getString(R.string.about_link), sans, 14, cMuted);
        about.setPaintFlags(about.getPaintFlags() | Paint.UNDERLINE_TEXT_FLAG);
        about.setGravity(Gravity.CENTER_VERTICAL);
        about.setMinHeight(dp(48));
        about.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle(R.string.about_title)
                .setMessage(R.string.about_body)
                .setPositiveButton(android.R.string.ok, null)
                .show());
        homeContent.addView(about, lp(WRAP, WRAP, 0, 32, 0, 0));
    }

    private View wordOfDayCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_card);
        card.setPadding(dp(20), dp(20), dp(20), dp(20));
        card.addView(label(getString(R.string.word_of_day), cAccent));

        TextView word = text(wordOfDay.word, serifBold, 34, cInk);
        card.addView(word, lp(MATCH, WRAP, 0, 8, 0, 0));

        TextView preview = text(wordOfDay.preview, sans, 16, cInk);
        preview.setLineSpacing(0, 1.25f);
        preview.setMaxLines(3);
        preview.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(preview, lp(MATCH, WRAP, 0, 6, 0, 0));

        card.setClickable(true);
        card.setFocusable(true);
        card.setOnClickListener(v -> open(wordOfDay.word));
        return card;
    }

    private void showEntry(Entry entry) {
        currentWord = entry.word;
        resultContent.removeAllViews();

        TextView head = text(entry.word, serifBold, 42, cInk);
        if (Build.VERSION.SDK_INT >= 28) head.setAccessibilityHeading(true);
        resultContent.addView(head, lp(MATCH, WRAP, 0, 8, 0, 0));

        LinearLayout pron = new LinearLayout(this);
        pron.setGravity(Gravity.CENTER_VERTICAL);
        ImageButton speak = new ImageButton(this);
        speak.setImageResource(R.drawable.ic_volume);
        speak.setScaleType(ImageView.ScaleType.CENTER);
        speak.setBackgroundResource(R.drawable.bg_speaker);
        speak.setContentDescription(getString(R.string.pronounce, entry.word));
        speak.setOnClickListener(v -> speak(entry.word));
        pron.addView(speak, new LinearLayout.LayoutParams(dp(48), dp(48)));
        if (entry.ipa != null) {
            TextView ipa = text("/" + entry.ipa + "/", sans, 18, cMuted);
            pron.addView(ipa, lp(WRAP, WRAP, 14, 0, 0, 0));
        }
        resultContent.addView(pron, lp(MATCH, WRAP, 0, 8, 0, 0));

        String lastPos = null;
        int number = 0;
        for (Entry.Sense sense : entry.senses) {
            if (!sense.pos.equals(lastPos)) {
                lastPos = sense.pos;
                number = 0;
                resultContent.addView(posHeader(sense.pos), lp(MATCH, WRAP, 0, 28, 0, 4));
            }
            number++;
            resultContent.addView(senseView(number, sense), lp(MATCH, WRAP, 0, 14, 0, 0));
        }

        show(resultScroll);
        resultScroll.post(() -> resultScroll.scrollTo(0, 0));
    }

    private View posHeader(String pos) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = text(pos, serifItalic, 22, cAccent);
        if (Build.VERSION.SDK_INT >= 28) name.setAccessibilityHeading(true);
        row.addView(name, new LinearLayout.LayoutParams(WRAP, WRAP));
        View rule = new View(this);
        rule.setBackgroundColor(getColor(R.color.line));
        row.addView(rule, lp(0, dp(1), 12, 0, 0, 0, 1f));
        return row;
    }

    private View senseView(int number, Entry.Sense sense) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        TextView num = text(String.valueOf(number), sansSemi, 15, cMuted);
        num.setMinWidth(dp(30));
        num.setPadding(0, dp(2), 0, 0);
        row.addView(num, new LinearLayout.LayoutParams(WRAP, WRAP));

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        row.addView(body, new LinearLayout.LayoutParams(0, WRAP, 1f));

        TextView def = text(sense.definition, sans, 17, cInk);
        def.setLineSpacing(0, 1.25f);
        body.addView(def, new LinearLayout.LayoutParams(MATCH, WRAP));

        for (String ex : sense.examples) {
            TextView t = text("“" + ex + "”", serifItalic, 16, cMuted);
            t.setLineSpacing(0, 1.2f);
            body.addView(t, lp(MATCH, WRAP, 0, 6, 0, 0));
        }

        if (!sense.synonyms.isEmpty()) {
            FlowLayout flow = new FlowLayout(this);
            flow.setGaps(dp(8), dp(8));
            TextView label = label(getString(R.string.similar), cMuted);
            label.setGravity(Gravity.CENTER_VERTICAL);
            label.setMinHeight(dp(40));
            label.setPadding(0, 0, dp(4), 0);
            flow.addView(label);
            for (String syn : sense.synonyms) flow.addView(chip(syn));
            body.addView(flow, lp(MATCH, WRAP, 0, 10, 0, 0));
        }
        return row;
    }

    private void showNotFound(String q, List<String> similar) {
        currentWord = null;
        resultContent.removeAllViews();
        resultContent.addView(text(getString(R.string.no_entry, q), serifBold, 30, cInk),
                lp(MATCH, WRAP, 0, 8, 0, 0));
        if (similar != null && !similar.isEmpty()) {
            resultContent.addView(text(getString(R.string.try_these), sans, 16, cMuted),
                    lp(MATCH, WRAP, 0, 12, 0, 0));
            FlowLayout flow = new FlowLayout(this);
            flow.setGaps(dp(8), dp(8));
            for (String w : similar) flow.addView(chip(w));
            resultContent.addView(flow, lp(MATCH, WRAP, 0, 12, 0, 0));
        } else {
            resultContent.addView(text(getString(R.string.nothing_similar), sans, 16, cMuted),
                    lp(MATCH, WRAP, 0, 12, 0, 0));
        }
        show(resultScroll);
        resultScroll.post(() -> resultScroll.scrollTo(0, 0));
    }

    // ------------------------------------------------------------------ small pieces

    private TextView chip(String word) {
        TextView t = text(word, sans, 15, cInk);
        t.setBackgroundResource(R.drawable.bg_chip);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(40));
        t.setPadding(dp(14), 0, dp(14), 0);
        t.setClickable(true);
        t.setFocusable(true);
        t.setContentDescription(getString(R.string.look_up, word));
        t.setOnClickListener(v -> open(word));
        return t;
    }

    private TextView label(String s, int color) {
        TextView t = text(s, sansSemi, 12, color);
        t.setLetterSpacing(0.12f);
        return t;
    }

    private TextView text(CharSequence s, Typeface face, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTypeface(face);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        return t;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** Layout params with margins given in dp. */
    private LinearLayout.LayoutParams lp(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMargins(dp(l), dp(t), dp(r), dp(b));
        return p;
    }

    private LinearLayout.LayoutParams lp(int w, int h, int l, int t, int r, int b, float weight) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h, weight);
        p.setMargins(dp(l), dp(t), dp(r), dp(b));
        return p;
    }

    private void setInput(String text) {
        silent = true;
        input.setText(text);
        input.setSelection(text.length());
        silent = false;
        clearButton.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void hideKeyboard() {
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
    }

    private void speak(String word) {
        if (!ttsReady) {
            Toast.makeText(this, R.string.tts_unavailable, Toast.LENGTH_LONG).show();
            return;
        }
        tts.speak(word, TextToSpeech.QUEUE_FLUSH, null, "lexicon");
    }

    // ------------------------------------------------------------------ history

    private List<String> loadHistory() {
        List<String> out = new ArrayList<>();
        String saved = prefs.getString("recent", "");
        if (saved != null && !saved.isEmpty()) {
            for (String w : saved.split("\n")) {
                if (!w.isEmpty()) out.add(w);
            }
        }
        return out;
    }

    private void addHistory(String word) {
        List<String> list = loadHistory();
        list.removeIf(w -> w.equalsIgnoreCase(word));
        list.add(0, word);
        while (list.size() > MAX_HISTORY) list.remove(list.size() - 1);
        prefs.edit().putString("recent", TextUtils.join("\n", list)).apply();
    }

    // ------------------------------------------------------------------ suggestions list

    private final class SuggestionAdapter extends BaseAdapter {
        private List<DictionaryRepo.Suggestion> items = new ArrayList<>();

        void set(List<DictionaryRepo.Suggestion> list) {
            items = list;
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public DictionaryRepo.Suggestion getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row;
            TextView word;
            TextView preview;
            if (convertView == null) {
                row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(dp(64));
                row.setPadding(dp(24), dp(12), dp(24), dp(12));
                row.setBackgroundResource(R.drawable.bg_row);
                word = text("", sansSemi, 18, cInk);
                preview = text("", sans, 14, cMuted);
                preview.setMaxLines(1);
                preview.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(word, new LinearLayout.LayoutParams(MATCH, WRAP));
                row.addView(preview, new LinearLayout.LayoutParams(MATCH, WRAP));
                row.setTag(new TextView[]{word, preview});
            } else {
                row = (LinearLayout) convertView;
                TextView[] views = (TextView[]) row.getTag();
                word = views[0];
                preview = views[1];
            }
            DictionaryRepo.Suggestion s = items.get(position);
            word.setText(s.word);
            preview.setText(s.preview);
            return row;
        }
    }
}
