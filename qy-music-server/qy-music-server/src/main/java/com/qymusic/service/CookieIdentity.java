package com.qymusic.service;

final class CookieIdentity {
    private CookieIdentity() {}
    static String value(String cookie, String key) {
        if (cookie == null || cookie.length() > 16384) return "";
        for (String part : cookie.split(";")) {
            String[] pair = part.trim().split("=", 2);
            if (pair.length == 2 && key.equalsIgnoreCase(pair[0].trim())) return pair[1].trim();
        }
        return "";
    }
    static boolean matches(String value, long expected) {
        try { return expected > 0 && Long.parseLong(value) == expected; }
        catch (NumberFormatException ignored) { return false; }
    }
}
