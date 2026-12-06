package com.taskforge.security;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Redacts embedded credentials, tokens, and sensitive fields from exception messages,
 * audit events, logs, and diagnostic payloads/exports.
 */
public final class SecretRedactor {

    public static final String REDACTED = "[REDACTED]";

    private static final Pattern URI_USERINFO_PATTERN = Pattern.compile(
            "([a-zA-Z][a-zA-Z0-9+.:-]*://[^\\s:/@]+:)([^\\s/]+)(@)"
    );

    private static final Pattern JSON_SECRET_FIELD_PATTERN = Pattern.compile(
            "(?i)(\"(?:password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|secret[_-]?key|private[_-]?key|client[_-]?secret|authorization|auth[_-]?token|bearer|connection[_-]?string|database[_-]?url|db[_-]?pass(?:word)?)\"\\s*:\\s*\")((?:[^\"\\\\]|\\\\.)*)(\")"
    );

    private static final Pattern KV_SECRET_PATTERN = Pattern.compile(
            "(?i)(\\b(?:password|passwd|secret|api[_-]?key|access[_-]?key|secret[_-]?key|private[_-]?key|client[_-]?secret|auth[_-]?token|db[_-]?pass(?:word)?)\\b\\s*[=:]\\s*)(?!\\s*(?:\\[REDACTED\\]|\"))([^\\s,;\"'}]+)"
    );

    private static final Pattern BEARER_PATTERN = Pattern.compile(
            "(?i)(Bearer\\s+)[A-Za-z0-9\\-._~+/]+=*"
    );

    private static final Pattern TOKEN_PREFIX_PATTERN = Pattern.compile(
            "\\b(?:ghp_[A-Za-z0-9]{10,}|github_pat_[A-Za-z0-9_]{10,}|AKIA[0-9A-Z]{16}|sk-[A-Za-z0-9]{16,})\\b"
    );

    private static final Pattern PEM_KEY_PATTERN = Pattern.compile(
            "-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----"
    );

    private SecretRedactor() {
    }

    public static String redactText(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = PEM_KEY_PATTERN.matcher(text).replaceAll(REDACTED);
        result = URI_USERINFO_PATTERN.matcher(result).replaceAll("$1" + REDACTED + "$3");
        result = JSON_SECRET_FIELD_PATTERN.matcher(result)
                .replaceAll(mr -> Matcher.quoteReplacement(mr.group(1) + REDACTED + mr.group(3)));
        result = KV_SECRET_PATTERN.matcher(result)
                .replaceAll(mr -> Matcher.quoteReplacement(mr.group(1) + REDACTED));
        result = BEARER_PATTERN.matcher(result)
                .replaceAll(mr -> Matcher.quoteReplacement(mr.group(1) + REDACTED));
        result = TOKEN_PREFIX_PATTERN.matcher(result).replaceAll(REDACTED);
        return result;
    }

    public static String redactPayload(String payload) {
        return redactText(payload);
    }
}
