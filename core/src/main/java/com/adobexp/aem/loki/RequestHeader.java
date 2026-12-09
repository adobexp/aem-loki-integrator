/*
 * Copyright (c) Adobexp. Licensed under the terms in the LICENSE file.
 */
package com.adobexp.aem.loki;

import java.net.http.HttpRequest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Parsed extra HTTP request header sent with every Loki push, from the
 * {@code headers} OSGi property. Typical uses are a shared-secret header
 * checked by a load balancer listener rule in front of Loki, or
 * {@code X-Scope-OrgID} for a multi-tenant Loki.
 *
 * <p>Entries take the form {@code "Name: Value"} or {@code "Name=Value"};
 * the earliest {@code ':'} or {@code '='} separates name and value (neither
 * character is legal in a header name, so values may contain both). Blank
 * entries and entries starting with {@code #} are skipped. When a name
 * appears more than once (case-insensitive) the last entry wins.
 *
 * <p>Every header is validated once, at activation, with the JDK's own
 * {@link HttpRequest.Builder#header(String, String)} check, so illegal
 * names, CR/LF in values and JDK-restricted headers ({@code Host},
 * {@code Content-Length}, {@code Connection}, ...) are rejected up front
 * instead of failing every push. Headers the forwarder manages itself
 * ({@code Content-Type}, {@code Content-Encoding}, and
 * {@code Authorization} while basic auth is configured) are rejected too.
 *
 * <p>Header values often carry secrets, so they are never logged; only
 * header names appear in diagnostics.
 */
final class RequestHeader {

    private static final Logger LOG = LoggerFactory.getLogger(RequestHeader.class);

    private static final String AUTHORIZATION = "authorization";

    final String name;
    final String value;

    RequestHeader(String name, String value) {
        this.name = name;
        this.value = value;
    }

    @Override
    public String toString() {
        // Never expose the value: it is frequently a secret.
        return name;
    }

    /**
     * @param raw           the configured entries; may be {@code null}
     * @param basicAuthUsed {@code true} when username/password produce an
     *                      {@code Authorization} header, which then cannot
     *                      be overridden here
     */
    static List<RequestHeader> parse(String[] raw, boolean basicAuthUsed) {
        if (raw == null || raw.length == 0) {
            return Collections.emptyList();
        }
        final Map<String, RequestHeader> merged = new LinkedHashMap<>();
        for (String entry : raw) {
            if (entry == null) {
                continue;
            }
            final String e = entry.trim();
            if (e.isEmpty() || e.startsWith("#")) {
                continue;
            }
            final int sep = firstSeparator(e);
            if (sep <= 0) {
                LOG.warn("Ignoring malformed Loki request header entry (expected 'Name: Value')");
                continue;
            }
            final String name = e.substring(0, sep).trim();
            final String value = e.substring(sep + 1).trim();
            final String lower = name.toLowerCase(Locale.ROOT);
            if (value.isEmpty()) {
                LOG.warn("Ignoring Loki request header '{}': empty value", name);
                continue;
            }
            if ("content-type".equals(lower) || "content-encoding".equals(lower)) {
                LOG.warn("Ignoring Loki request header '{}': managed by the forwarder", name);
                continue;
            }
            if (AUTHORIZATION.equals(lower) && basicAuthUsed) {
                LOG.warn("Ignoring Loki request header '{}': username/password already set "
                        + "basic auth; clear them to send a custom Authorization header", name);
                continue;
            }
            if (!isAcceptedByHttpClient(name, value)) {
                LOG.warn("Ignoring Loki request header '{}': illegal name or value, or a header "
                        + "restricted by java.net.http (Host, Content-Length, Connection, ...)", name);
                continue;
            }
            if (value.contains("$[")) {
                LOG.warn("Loki request header '{}' still contains a '$[' placeholder - check that "
                        + "the Cloud Manager variable / secret it references is defined", name);
            }
            if (merged.remove(lower) != null) {
                LOG.warn("Loki request header '{}' configured more than once - last entry wins", name);
            }
            merged.put(lower, new RequestHeader(name, value));
        }
        return Collections.unmodifiableList(new ArrayList<>(merged.values()));
    }

    private static int firstSeparator(String e) {
        final int colon = e.indexOf(':');
        final int eq = e.indexOf('=');
        if (colon < 0) {
            return eq;
        }
        if (eq < 0) {
            return colon;
        }
        return Math.min(colon, eq);
    }

    private static boolean isAcceptedByHttpClient(String name, String value) {
        try {
            HttpRequest.newBuilder().header(name, value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
