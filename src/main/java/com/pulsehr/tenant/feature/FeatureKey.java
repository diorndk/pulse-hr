package com.pulsehr.tenant.feature;

/**
 * Registry of tenant-configurable feature keys.
 * New custom capabilities can be added here and wired to a plugin without modifying core services.
 */
public enum FeatureKey {
    GEOFENCE_CHECK,
    IP_WHITELIST_CHECK,
    WFH_EXEMPTION,
    CUSTOM_PAYROLL_FORMULA,
    PAYROLL_FLAT_TAX,
    OUTBOUND_WEBHOOK
}
