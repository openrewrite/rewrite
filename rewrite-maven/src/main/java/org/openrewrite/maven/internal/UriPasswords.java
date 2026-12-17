/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.maven.internal;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// Removes passwords from the userinfo of URLs such as `https://user:password@host/`, keeping the user name.
/// Passwords are often not percent-encoded, so `@`, `/`, `?` and `#` in them are tolerated where unambiguous.
public final class UriPasswords {
    private static final Pattern URL = Pattern.compile("[a-zA-Z][a-zA-Z0-9+.-]*://[^\\s<>\"']*");
    private static final Pattern PORT_THEN_PATH = Pattern.compile("\\d+[/?#].*");

    private UriPasswords() {
    }

    public static String redact(String uri) {
        int schemeEnd = uri.indexOf("://");
        if (schemeEnd < 0) {
            return uri;
        }
        int userInfoStart = schemeEnd + 3;
        int firstAt = uri.indexOf('@', userInfoStart);
        int colon = uri.indexOf(':', userInfoStart);
        if (firstAt < 0 || colon < 0 || colon > firstAt || containsAny(uri, userInfoStart, colon, "/?#")) {
            return uri;
        }
        int at = uri.lastIndexOf('@', authorityEnd(uri, firstAt));
        if (PORT_THEN_PATH.matcher(uri.substring(colon + 1, firstAt)).matches()) {
            return uri;
        }
        return uri.substring(0, colon) + uri.substring(at);
    }

    /// Redacts every URL found in free text, such as serialized settings.
    public static String redactAll(String text) {
        Matcher matcher = URL.matcher(text);
        StringBuffer redacted = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(redacted, Matcher.quoteReplacement(redact(matcher.group())));
        }
        return matcher.appendTail(redacted).toString();
    }

    private static int authorityEnd(String uri, int from) {
        for (int i = from; i < uri.length(); i++) {
            if ("/?#".indexOf(uri.charAt(i)) >= 0) {
                return i;
            }
        }
        return uri.length();
    }

    private static boolean containsAny(String s, int from, int to, String chars) {
        for (int i = from; i < to; i++) {
            if (chars.indexOf(s.charAt(i)) >= 0) {
                return true;
            }
        }
        return false;
    }
}
