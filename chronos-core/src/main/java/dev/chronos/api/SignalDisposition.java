package dev.chronos.api;

/** Result of a delivery, observed in the same transaction that processed it. */
public enum SignalDisposition { BUFFERED, CONSUMED, DUPLICATE, LATE }
