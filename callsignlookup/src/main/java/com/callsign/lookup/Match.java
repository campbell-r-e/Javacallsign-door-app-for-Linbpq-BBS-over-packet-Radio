package com.callsign.lookup;

/** One line of a search result. */
record Match(long id, String call, String name, String operatorClass, String city, String state,
        String status, String sortName) {}
