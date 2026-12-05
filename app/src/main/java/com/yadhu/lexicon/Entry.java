package com.yadhu.lexicon;

import java.util.ArrayList;
import java.util.List;

/** One dictionary headword with all of its meanings. */
final class Entry {

    /** A single meaning of a word. */
    static final class Sense {
        String pos;
        String definition;
        final List<String> examples = new ArrayList<>();
        final List<String> synonyms = new ArrayList<>();
    }

    String word;
    /** IPA without the surrounding slashes, or null when unknown. */
    String ipa;
    final List<Sense> senses = new ArrayList<>();
}
