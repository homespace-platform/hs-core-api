package com.hs.payment.service;

/** Implemented by the contract module. Pausing reminders does not cancel debts. */
public interface PaymentReminderPolicy {
    boolean paused(String contractId);
}
