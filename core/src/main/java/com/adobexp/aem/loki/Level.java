/*
 * Copyright (c) Adobexp. Licensed under the terms in the LICENSE file.
 */
package com.adobexp.aem.loki;

/**
 * Log levels used for filtering and labelling forwarded events. Ordered
 * from most severe (lowest {@link #ordinal()}) to least severe so that
 * threshold comparisons in {@link LoggerFilter#matches(String, Level)} can
 * reuse the natural enum ordering.
 */
enum Level {
    AUDIT, ERROR, WARN, INFO, DEBUG, TRACE
}
