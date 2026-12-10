package com.taskforge.security;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Redacts embedded credentials, tokens, and sensitive fields from exception messages,
 * audit events, logs, and diagnostic payloads/exports.
 */
public final class SecretRedactor {

    public static final String REDACTED = "[REDACTED]";

    private static final String BS = "\\\\";
    private static final String BS2 = BS + BS;
    private static final String BS3 = BS + BS + BS;
    private static final String BS4 = BS2 + BS2;
    private static final String ESCAPED_DQ = BS + "\"";
    private static final String ESCAPED_SQ = BS + "'";
    private static final String JSON_ESCAPED_SQ = BS2 + "'";

    // Inside \"...\", preserve backslash parity so \\\" stays inside the value while \\" terminates cleanly at the enclosing JSON quote.
    private static final String ESCAPED_DQ_BODY =
            "(?:[^\"\\\\]|" + BS + "++[^\"\\\\]|(?:" + BS4 + ")*+" + BS3 + "\")*+(?:" + BS4 + ")*+";

    private static final String ESCAPED_DQ_UNCLOSED_BODY =
            "(?:[^\"\\\\]|" + BS + "++[^\"\\\\]|(?:" + BS4 + ")*+" + BS3 + "\")*+(?:" + BS2 + ")*+";

    // Inside \'...\' or \\'...\\', never cross an unescaped enclosing JSON quote ".
    private static final String ESCAPED_SQ_BODY =
            "(?:[^'\"\\\\]|'|(?:" + BS2 + ")*+" + BS + "\"|" + BS + "++[^'\"\\\\]|(?:" + BS4 + ")*+" + BS3 + "'|" + BS2 + "' )*+(?:" + BS4 + ")*+"
                    .replace(" ", "");

    private static final String JSON_ESCAPED_SQ_BODY =
            "(?:[^'\"\\\\]|'|(?:" + BS2 + ")*+" + BS + "\"|" + BS + "++[^'\"\\\\]|(?:" + BS4 + ")+')*+(?:" + BS4 + ")*+";

    private static final String UNQUOTED_TOKEN_VALUE =
            "(?:[^\\s,;\"'}\\\\]|" + BS2 + "|" + BS + "[^\\\\\"'\\s,;}])+";

    private static final Pattern URI_USERINFO_PATTERN = Pattern.compile(
            "([a-zA-Z][a-zA-Z0-9+.:-]*://[^\\s:/@]+:)((?:[^\\s/\"'\\\\]|\\\\.)+)(@)"
    );

    private static final String SECRET_KEY_NAMES =
            "(?:password|passwd|pwd|secret|token|x[_-]?api[_-]?key|api[_-]?key|access[_-]?key|access[_-]?token|refresh[_-]?token|id[_-]?token|session[_-]?token|secret[_-]?key|private[_-]?key|client[_-]?secret|authorization|auth[_-]?token|bearer|connection[_-]?string|database[_-]?url|db[_-]?url|db[_-]?pass(?:word)?)";

    private static final String AUTH_SCHEMES = "(?:Bearer|Basic|Token|ApiKey|Digest)";
    private static final String AUTHORIZATION_SCHEME_PREFIX = "(\\bauthorization\\b\\s*[=:]\\s*" + AUTH_SCHEMES + "\\s+)";
    private static final String KV_SECRET_PREFIX = "(\\b" + SECRET_KEY_NAMES + "\\b\\s*[=:]\\s*)";
    private static final String AUTH_SCHEME_PREFIX = "\\b((?:Bearer|Basic)\\s+)";

    private static final Pattern JSON_SECRET_FIELD_PATTERN = Pattern.compile(
            "(?i)(\"" + SECRET_KEY_NAMES + "\"\\s*:\\s*\")((?:[^\"\\\\]|\\\\.)*)(\")"
    );

    private static final Pattern JSON_UNQUOTED_SECRET_FIELD_PATTERN = Pattern.compile(
            "(?i)(\"" + SECRET_KEY_NAMES + "\"\\s*:\\s*)(?![\\s\"\\{\\[\\\\]|null\\b)([^\\s,}\\]\"'\\\\]+)"
    );

    private static final Pattern JSON_ESCAPED_SECRET_FIELD_PATTERN = Pattern.compile(
            "(?i)(" + ESCAPED_DQ + SECRET_KEY_NAMES + ESCAPED_DQ + "\\s*:\\s*" + ESCAPED_DQ + ")(?!\\[REDACTED\\]" + ESCAPED_DQ + ")(" + ESCAPED_DQ_BODY + ")(" + ESCAPED_DQ + ")"
    );

    private static final Pattern JSON_ESCAPED_UNQUOTED_SECRET_FIELD_PATTERN = Pattern.compile(
            "(?i)(" + ESCAPED_DQ + SECRET_KEY_NAMES + ESCAPED_DQ + "\\s*:\\s*)(?![\\s\"\\{\\[\\\\]|null\\b)([^\\s,}\\]\"'\\\\]+)"
    );

    private static final Pattern AUTHORIZATION_SCHEME_ESCAPED_DQ_PATTERN = escapedDqPattern(AUTHORIZATION_SCHEME_PREFIX);
    private static final Pattern AUTHORIZATION_SCHEME_ESCAPED_SQ_PATTERN = escapedSqPattern(AUTHORIZATION_SCHEME_PREFIX);
    private static final Pattern AUTHORIZATION_SCHEME_JSON_ESCAPED_SQ_PATTERN = jsonEscapedSqPattern(AUTHORIZATION_SCHEME_PREFIX);
    private static final Pattern AUTHORIZATION_SCHEME_QUOTED_KV_PATTERN = quotedPattern(AUTHORIZATION_SCHEME_PREFIX);
    private static final Pattern AUTHORIZATION_SCHEME_UNCLOSED_ESCAPED_DQ_PATTERN = unclosedEscapedDqPattern(AUTHORIZATION_SCHEME_PREFIX);

    private static final Pattern AUTHORIZATION_SCHEME_KV_PATTERN = Pattern.compile(
            "(?i)" + AUTHORIZATION_SCHEME_PREFIX + "(?!\\s*(?:\\[REDACTED\\]|" + BS + "?[\"']|" + BS2 + "'))(" + UNQUOTED_TOKEN_VALUE + ")"
    );

    private static final Pattern KV_ESCAPED_DQ_SECRET_PATTERN = escapedDqPattern(KV_SECRET_PREFIX);
    private static final Pattern KV_ESCAPED_SQ_SECRET_PATTERN = escapedSqPattern(KV_SECRET_PREFIX);
    private static final Pattern KV_JSON_ESCAPED_SQ_SECRET_PATTERN = jsonEscapedSqPattern(KV_SECRET_PREFIX);
    private static final Pattern KV_QUOTED_SECRET_PATTERN = quotedPattern(KV_SECRET_PREFIX);
    private static final Pattern KV_UNCLOSED_ESCAPED_DQ_PATTERN = unclosedEscapedDqPattern(KV_SECRET_PREFIX);

    private static final Pattern AUTH_SCHEME_ESCAPED_DQ_PATTERN = escapedDqPattern(AUTH_SCHEME_PREFIX);
    private static final Pattern AUTH_SCHEME_ESCAPED_SQ_PATTERN = escapedSqPattern(AUTH_SCHEME_PREFIX);
    private static final Pattern AUTH_SCHEME_JSON_ESCAPED_SQ_PATTERN = jsonEscapedSqPattern(AUTH_SCHEME_PREFIX);
    private static final Pattern AUTH_SCHEME_QUOTED_PATTERN = quotedPattern(AUTH_SCHEME_PREFIX);
    private static final Pattern AUTH_SCHEME_UNCLOSED_ESCAPED_DQ_PATTERN = unclosedEscapedDqPattern(AUTH_SCHEME_PREFIX);

    private static final Pattern AUTH_SCHEME_PATTERN = Pattern.compile(
            "(?i)" + AUTH_SCHEME_PREFIX + "[A-Za-z0-9\\-._~+/]+=*"
    );

    private static final Pattern KV_SECRET_PATTERN = Pattern.compile(
            "(?i)" + KV_SECRET_PREFIX + "(?!\\s*(?:\\[REDACTED\\]|" + BS + "?[\"']|" + BS2 + "'|" + AUTH_SCHEMES + "\\s))(" + UNQUOTED_TOKEN_VALUE + ")"
    );

    private static final Pattern TOKEN_PREFIX_PATTERN = Pattern.compile(
            "\\b(?:ghp_[A-Za-z0-9]{10,}|github_pat_[A-Za-z0-9_]{10,}|AKIA[0-9A-Z]{16}|sk-[A-Za-z0-9]{16,})\\b"
    );

    private static final Pattern PEM_KEY_PATTERN = Pattern.compile(
            "-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----"
    );

    private SecretRedactor() {
    }

    private static Pattern escapedDqPattern(String prefixRegex) {
        return Pattern.compile(
                "(?i)" + prefixRegex + "(" + ESCAPED_DQ + ")(?!\\[REDACTED\\]" + ESCAPED_DQ + ")(" + ESCAPED_DQ_BODY + ")" + ESCAPED_DQ
        );
    }

    private static Pattern escapedSqPattern(String prefixRegex) {
        return Pattern.compile(
                "(?i)" + prefixRegex + "(" + ESCAPED_SQ + ")(?!\\[REDACTED\\]" + ESCAPED_SQ + ")(" + ESCAPED_SQ_BODY + ")" + ESCAPED_SQ
        );
    }

    private static Pattern jsonEscapedSqPattern(String prefixRegex) {
        return Pattern.compile(
                "(?i)" + prefixRegex + "(" + JSON_ESCAPED_SQ + ")(?!\\[REDACTED\\]" + JSON_ESCAPED_SQ + ")(" + JSON_ESCAPED_SQ_BODY + ")" + JSON_ESCAPED_SQ
        );
    }

    private static Pattern quotedPattern(String prefixRegex) {
        return Pattern.compile(
                "(?i)" + prefixRegex + "(?!\\s*[\"']?\\[REDACTED\\])([\"'])((?:\\\\.|(?!\\2)[^\\\\])*)\\2"
        );
    }

    private static Pattern unclosedEscapedDqPattern(String prefixRegex) {
        return Pattern.compile(
                "(?i)(" + prefixRegex + ESCAPED_DQ + ")(?!\\[REDACTED\\](?:" + ESCAPED_DQ + "|\"|\\r|\\n|$))(" + ESCAPED_DQ_UNCLOSED_BODY + ")(?=\"|\\r|\\n|$)"
        );
    }

    private static String redactDelimited(Pattern pattern, String input) {
        return pattern.matcher(input)
                .replaceAll(mr -> Matcher.quoteReplacement(mr.group(1) + mr.group(2) + REDACTED + mr.group(2)));
    }

    public static String redactText(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = PEM_KEY_PATTERN.matcher(text).replaceAll(REDACTED);
        result = URI_USERINFO_PATTERN.matcher(result).replaceAll("$1" + REDACTED + "$3");
        result = JSON_SECRET_FIELD_PATTERN.matcher(result)
                .replaceAll(mr -> Matcher.quoteReplacement(mr.group(1) + REDACTED + mr.group(3)));
        result = JSON_UNQUOTED_SECRET_FIELD_PATTERN.matcher(result)
                .replaceAll(mr -> Matcher.quoteReplacement(mr.group(1) + "\"" + REDACTED + "\""));
        result = JSON_ESCAPED_SECRET_FIELD_PATTERN.matcher(result)
                .replaceAll(mr -> Matcher.quoteReplacement(mr.group(1) + REDACTED + mr.group(3)));
        result = JSON_ESCAPED_UNQUOTED_SECRET_FIELD_PATTERN.matcher(result)
                .replaceAll(mr -> Matcher.quoteReplacement(mr.group(1) + "\\\"" + REDACTED + "\\\""));

        result = redactDelimited(AUTHORIZATION_SCHEME_ESCAPED_DQ_PATTERN, result);
        result = redactDelimited(AUTHORIZATION_SCHEME_ESCAPED_SQ_PATTERN, result);
        result = redactDelimited(AUTHORIZATION_SCHEME_JSON_ESCAPED_SQ_PATTERN, result);
        result = redactDelimited(AUTHORIZATION_SCHEME_QUOTED_KV_PATTERN, result);
        result = AUTHORIZATION_SCHEME_UNCLOSED_ESCAPED_DQ_PATTERN.matcher(result)
                .replaceAll(mr -> Matcher.quoteReplacement(mr.group(1) + REDACTED));
        result = AUTHORIZATION_SCHEME_KV_PATTERN.matcher(result)
                .replaceAll(mr -> Matcher.quoteReplacement(mr.group(1) + REDACTED));

        result = redactDelimited(KV_ESCAPED_DQ_SECRET_PATTERN, result);
        result = redactDelimited(KV_ESCAPED_SQ_SECRET_PATTERN, result);
        result = redactDelimited(KV_JSON_ESCAPED_SQ_SECRET_PATTERN, result);
        result = redactDelimited(KV_QUOTED_SECRET_PATTERN, result);
        result = KV_UNCLOSED_ESCAPED_DQ_PATTERN.matcher(result)
                .replaceAll(mr -> Matcher.quoteReplacement(mr.group(1) + REDACTED));

        result = redactDelimited(AUTH_SCHEME_ESCAPED_DQ_PATTERN, result);
        result = redactDelimited(AUTH_SCHEME_ESCAPED_SQ_PATTERN, result);
        result = redactDelimited(AUTH_SCHEME_JSON_ESCAPED_SQ_PATTERN, result);
        result = redactDelimited(AUTH_SCHEME_QUOTED_PATTERN, result);
        result = AUTH_SCHEME_UNCLOSED_ESCAPED_DQ_PATTERN.matcher(result)
                .replaceAll(mr -> Matcher.quoteReplacement(mr.group(1) + REDACTED));
        result = AUTH_SCHEME_PATTERN.matcher(result)
                .replaceAll(mr -> Matcher.quoteReplacement(mr.group(1) + REDACTED));

        result = KV_SECRET_PATTERN.matcher(result)
                .replaceAll(mr -> Matcher.quoteReplacement(mr.group(1) + REDACTED));
        result = TOKEN_PREFIX_PATTERN.matcher(result).replaceAll(REDACTED);
        return result;
    }

    public static String redactPayload(String payload) {
        return redactText(payload);
    }
}
