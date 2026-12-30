package com.orbitals;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Locale;
import java.util.regex.Pattern;

record LaundryLocation(String state, String area, String zip) {
    private static final Pattern US_ADDRESS = Pattern.compile(
        ",\\s*([^,]+),\\s*([A-Z]{2})\\s+(\\d{5}(?:-\\d{4})?)(?:\\s*,\\s*(?:USA|United States))?\\s*$",
        Pattern.CASE_INSENSITIVE);

    static String state(String value) {
        String code = value.strip().toUpperCase(Locale.ROOT);
        Marketplace.check(code.isEmpty() || code.matches("[A-Z]{2}"), "Use a two-letter state code, such as TX");
        return code;
    }

    static String area(String value) {
        String area = value.strip();
        Marketplace.check(area.length() <= 100, "Use at most 100 characters for the area");
        return area;
    }

    static String zip(String value) {
        String code = value.strip();
        Marketplace.check(code.isEmpty() || code.matches("[0-9]{5}(-[0-9]{4})?"), "Enter a five-digit ZIP code or ZIP+4");
        return code;
    }

    static LaundryLocation fromAddress(String address) {
        var match = US_ADDRESS.matcher(address);
        if (!match.find()) return new LaundryLocation("", "", "");
        return new LaundryLocation(match.group(2).toUpperCase(Locale.ROOT), match.group(1).strip(), match.group(3));
    }

    static LaundryLocation forStorefront(JsonNode shop) {
        var parsed = fromAddress(Marketplace.value(shop, "address"));
        return new LaundryLocation(
            explicitOr(Marketplace.value(shop, "state"), parsed.state),
            explicitOr(Marketplace.value(shop, "city"), parsed.area),
            explicitOr(Marketplace.value(shop, "postalCode"), parsed.zip));
    }

    private static String explicitOr(String explicit, String fallback) {
        return explicit.isEmpty() ? fallback : explicit;
    }

    static boolean matches(JsonNode shop, LaundryLocation filter) {
        var location = forStorefront(shop);
        return (filter.state.isEmpty() || filter.state.equalsIgnoreCase(location.state))
            && (filter.area.isEmpty() || filter.area.equalsIgnoreCase(location.area)
                || filter.area.equalsIgnoreCase(Marketplace.value(shop, "district")))
            && (filter.zip.isEmpty() || (location.zip.equals(filter.zip.substring(0, 5))
                || location.zip.startsWith(filter.zip.substring(0, 5) + "-")));
    }
}
