package com.sodol.japp.cli_util_apps.test;

import com.sodol.japp.webview2.DS_WinSpellChecker;

import java.util.List;

/**
 * Non-UI check of the Windows Spell Checking API binding: a misspelled word yields
 * suggestions, a correct word yields null. Needs an STA thread, so CoInitializeEx runs
 * first (the SWT UI thread already has one in the real app).
 */
public class WinSpellCheckerChecks {
    private static int checks;
    private static int failures;

    public static void main(String[] args) {
        int hr = DS_WinSpellChecker.coInitializeApartmentThreaded();
        System.out.println("CoInitializeEx: 0x" + Integer.toHexString(hr));

        DS_WinSpellChecker checker = new DS_WinSpellChecker("en-US");
        equal("en-US", checker.getLanguageTag(), "Language tag");

        List<String> teh = checker.suggest("teh");
        System.out.println("suggest(teh) = " + teh);
        equal(true, teh != null && !teh.isEmpty(), "Misspelled word has suggestions");
        equal(true, teh != null && teh.contains("the"), "Suggestions include the obvious fix");

        List<String> hello = checker.suggest("hello");
        System.out.println("suggest(hello) = " + hello);
        equal(null, hello, "Correct word reports null");

        List<String> gibberish = checker.suggest("xqzjvwk");
        System.out.println("suggest(xqzjvwk) = " + gibberish);
        equal(true, gibberish != null, "Gibberish is misspelled (list may be empty)");

        checker.dispose();

        DS_WinSpellChecker byLocale = DS_WinSpellChecker.forDefaultLocale();
        System.out.println("forDefaultLocale() -> " + byLocale.getLanguageTag());
        byLocale.dispose();

        System.out.println(checks + " checks, " + failures + " failures");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void equal(Object expected, Object actual, String what) {
        checks++;
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + what + " expected=" + expected + " actual=" + actual);
        }
    }
}
