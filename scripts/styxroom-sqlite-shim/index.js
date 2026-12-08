// A stand-in for `better-sqlite3` over Node's built-in `node:sqlite`.
//
// StyxRoom's server imports `better-sqlite3`, whose prebuilt bindings are
// glibc-only and cannot load on Android. `node:sqlite` is compiled into the
// Node 24 runtime the app already ships, so the same SQL runs with no native
// module to cross-compile. `assets/server.js` made the same trade for the
// bundled Styx Router, and its comment there is the precedent for this file.
//
// CommonJS on purpose. StyxRoom reaches for this module two ways: the server
// bundle does `import Database from "better-sqlite3"`, and `dist/server-deps.js`
// does `createRequire(...)("better-sqlite3")` as a startup preflight. An ESM-only
// package satisfies the first and fails the second with "Database is not a
// constructor", which is how this was found. One CommonJS module satisfies both:
// Node's ESM loader exposes `module.exports` as the default binding.
//
// The surface implemented here is what StyxRoom actually calls, not the whole
// better-sqlite3 API: prepare/exec/pragma/transaction/close on the database,
// and get/all/run/iterate/pluck/raw/columns on a statement. `backup()` and the
// user-defined-function entry points are not called on any code path the server
// takes; they throw rather than silently doing nothing, so a future upgrade
// that starts depending on them fails loudly at the call site.
//
// Differences from better-sqlite3 that matter to callers:
//   * `pragma("name = value")` returns undefined; better-sqlite3 does the same.
//   * Rows are null-prototype objects from node:sqlite. Callers here read
//     properties only, so this is not observable, but it is not identical.
//   * `transaction()` does not support nested independent transactions; a call
//     made inside an open one joins it, which matches better-sqlite3's
//     savepoint behaviour closely enough for the server's use.

"use strict";

const { DatabaseSync } = require("node:sqlite");

class Statement {
    constructor(statement) {
        this.statement = statement;
        this.pluckMode = false;
        this.rawMode = false;
    }

    pluck(enabled = true) {
        this.pluckMode = enabled;
        return this;
    }

    raw(enabled = true) {
        this.rawMode = enabled;
        return this;
    }

    shape(row) {
        if (row === undefined) return undefined;
        if (this.pluckMode) {
            const keys = Object.keys(row);
            return keys.length ? row[keys[0]] : undefined;
        }
        if (this.rawMode) return Object.values(row);
        return row;
    }

    get(...params) {
        return this.shape(this.statement.get(...params));
    }

    all(...params) {
        return this.statement.all(...params).map((row) => this.shape(row));
    }

    run(...params) {
        return this.statement.run(...params);
    }

    iterate(...params) {
        return this.statement.iterate(...params);
    }

    columns() {
        return this.statement.columns();
    }
}

class Database {
    constructor(filename = ":memory:", options = {}) {
        this.db = new DatabaseSync(filename, options);
        this.open = true;
        this.inTransaction = false;
    }

    prepare(sql) {
        return new Statement(this.db.prepare(sql));
    }

    exec(sql) {
        this.db.exec(sql);
        return this;
    }

    close() {
        if (this.open) {
            this.db.close();
            this.open = false;
        }
        return this;
    }

    pragma(statement, options) {
        const text = String(statement).trim();
        if (text.includes("=")) {
            const [name, ...rest] = text.split("=");
            this.db.exec(`PRAGMA ${name.trim()} = ${rest.join("=").trim()}`);
            return undefined;
        }
        const rows = this.db.prepare(`PRAGMA ${text}`).all();
        if (options && options.simple) {
            const first = rows[0];
            if (!first) return undefined;
            const keys = Object.keys(first);
            return keys.length ? first[keys[0]] : undefined;
        }
        return rows;
    }

    transaction(fn) {
        const wrapped = (...params) => {
            if (this.inTransaction) return fn(...params);
            this.db.exec("BEGIN");
            this.inTransaction = true;
            try {
                const result = fn(...params);
                this.db.exec("COMMIT");
                return result;
            } catch (error) {
                this.db.exec("ROLLBACK");
                throw error;
            } finally {
                this.inTransaction = false;
            }
        };
        // better-sqlite3 exposes these as separate entry points; StyxRoom
        // calls the plain one, but the names are kept so an upgrade that
        // reaches for them gets a working transaction rather than a TypeError.
        wrapped.deferred = wrapped;
        wrapped.immediate = wrapped;
        wrapped.exclusive = wrapped;
        return wrapped;
    }

    backup() {
        throw new Error("better-sqlite3 stand-in: backup() is not implemented over node:sqlite");
    }

    function() {
        throw new Error("better-sqlite3 stand-in: function() is not implemented over node:sqlite");
    }

    aggregate() {
        throw new Error("better-sqlite3 stand-in: aggregate() is not implemented over node:sqlite");
    }

    loadExtension() {
        throw new Error("better-sqlite3 stand-in: loadExtension() is not implemented over node:sqlite");
    }

    serialize() {
        throw new Error("better-sqlite3 stand-in: serialize() is not implemented over node:sqlite");
    }

    table() {
        throw new Error("better-sqlite3 stand-in: table() is not implemented over node:sqlite");
    }
}

module.exports = Database;
