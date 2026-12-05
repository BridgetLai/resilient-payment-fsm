package com.resilientpay.payment.service;

/** Writes one validated audit record to the audit store. */
public interface AuditLogWriter {

    /**
     * Inserts one audit record.
     *
     * @param record validated record
     */
    void insert(AuditRecord record);
}
