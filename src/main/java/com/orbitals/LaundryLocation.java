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

    static boolean matches(JsonNode shop, LaundryLocation filter) {
        String address = Marketplace.value(shop, "address");
        var parts = US_ADDRESS.matcher(address);
        boolean parsed = parts.find();
        String state = Marketplace.value(shop, "state");
        if (state.isEmpty() && parsed) state = parts.group(2);
        String city = Marketplace.value(shop, "city");
        if (city.isEmpty() && parsed) city = parts.group(1).strip();
        String zip = Marketplace.value(shop, "postalCode");
        if (zip.isEmpty() && parsed) zip = parts.group(3);
        return (filter.state.isEmpty() || filter.state.equalsIgnoreCase(state))
            && (filter.area.isEmpty() || filter.area.equalsIgnoreCase(city)
                || filter.area.equalsIgnoreCase(Marketplace.value(shop, "district")))
            && (filter.zip.isEmpty() || (zip.equals(filter.zip.substring(0, 5)) || zip.startsWith(filter.zip.substring(0, 5) + "-")));
    }
}
