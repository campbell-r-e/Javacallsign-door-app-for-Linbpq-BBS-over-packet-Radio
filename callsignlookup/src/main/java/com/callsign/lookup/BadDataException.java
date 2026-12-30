package com.callsign.lookup;

/** The downloaded or given data is not good enough to replace the current database. */
final class BadDataException extends Exception {
    private static final long serialVersionUID = 1L;

    BadDataException(String message) {
        super(message);
    }
}
