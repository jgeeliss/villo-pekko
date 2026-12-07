package be.villo.domain;

import java.util.Locale;

/**
 * How every number is printed in this project's console and log output: the Belgian way,
 * with periods between thousands and a comma for decimals (1.000.000 and 0,54).
 *
 * Use it with String.format and printf, and the %,d or %,.1f patterns (the comma in the
 * pattern means "group the thousands"):
 *
 *   String.format(Numbers.FORMAT, "%,d trips", 2000)   gives "2.000 trips"
 */
public final class Numbers {

    public static final Locale FORMAT = Locale.forLanguageTag("nl-BE");

    /** Only a constant: no instances. */
    private Numbers() {
    }
}
