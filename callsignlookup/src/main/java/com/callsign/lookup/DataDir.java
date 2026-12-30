package com.callsign.lookup;

import java.nio.file.Path;

/** The files kept in the data directory. */
record DataDir(Path root) {
    Path database() {
        return root.resolve("fcc.db");
    }

    Path newDatabase() {
        return root.resolve("fcc.db.new");
    }

    Path zip() {
        return root.resolve("l_amat.zip");
    }

    Path partial() {
        return root.resolve("l_amat.zip.part");
    }

    Path partialInfo() {
        return root.resolve("l_amat.zip.part.info");
    }

    Path state() {
        return root.resolve("state.properties");
    }

    Path lock() {
        return root.resolve("update.lock");
    }

    Path log() {
        return root.resolve("update.log");
    }
}
