# callsign-lookup

Search the FCC amateur license database offline, by hand or as a door on a
packet radio BBS. The data comes from the FCC once a week; lookups never need
the Internet.

This is the FCC's public record, and it includes licensees' mailing addresses.

## Install

You need Java 17 or newer. To build you also need Maven. From a clean clone:

    mvn -f callsignlookup/pom.xml package

That makes one file, `callsignlookup/target/callsign-lookup.jar`. Copy it where
you like. Below, `callsign` means `java -Xmx256m -jar /where/callsign-lookup.jar`.

## Data directory

The database lives in `--data DIR`, else `$CALLSIGN_DATA`, else
`~/.callsign-lookup`. If the BBS runs the door as another user, give both the
same `--data DIR`. The door only needs to read it.

## First update

    callsign --data DIR update

This downloads about 193 MB, builds the database and prints what it loaded.
The finished database is about 1.2 GB. An update builds the new one beside the
old one, so **keep about 3 GB free**. On an old laptop, using one processor,
building took about 8 minutes; searches keep working meanwhile.

If you already have the zip: `callsign --data DIR update --file l_amat.zip`.

## Weekly update

    callsign --data DIR install-schedule

It shows exactly what it will add for your user (a systemd user timer, a
crontab line, or a launchd agent on macOS) and asks first. `--remove` takes it
out again. Where it cannot set one up, it prints the line to add by hand.

The job runs every hour and does nothing unless the data is a week old or a
retry is due, so a machine that was switched off catches up. An unchanged FCC
file is not downloaded again. After a failure (no Internet, FCC site down, bad
file, full disk) the old data stays in use, the reason goes to `update.log`, and
it tries again after 1, 2, 4, 8, 16 hours, then daily.

With systemd, run `loginctl enable-linger` if the timer should run while you
are logged out. With cron, the cron service must be running.

## By hand

    callsign lookup W1AW
    callsign lookup 'W1A*'
    callsign full W1AW
    callsign name SMITH, JOHN
    callsign city NEWINGTON, CT
    callsign zip 06111
    callsign club NEWINGTON, CT
    callsign old CALL

Add `--all` to include expired and canceled licenses.

## What callers see

    callsign door

- A greeting and the date of the FCC data, with a note if it is over 30 days old.
- A search result is one line per license: call sign, name, class, city, state,
  status. Five lines at a time; `M` for more. At most 1000 matches.
- One call sign shows the main record with the mailing address.
- `FULL W1AW` shows every non-empty field of every table, 16 lines at a time.
  FCC codes are spelled out where the FCC defines them.
- `ALL` in front includes expired and canceled licenses. `H` is help. `B`, `Q`
  or `BYE` leaves.

Plain ASCII, lines of at most 78 characters, no color or cursor control. There
is no county search: the amateur files have no county.

`--width N` (40 to 132, default 78) sets the line width, for the door and for
searches by hand. Below 78, a result that does not fit continues on an indented
line, so class, city, state and status are never cut off; a page is still five
results. At 78 and wider a result is one line and a very long name is
shortened.

Options: `--idle SECONDS` (default 300, 0 for none) drops a silent caller.
`--callsign-first` treats the first line as the caller's call sign.

## LinBPQ door

**Tried in a closed lab, not on a live node or a real radio** (see Tested).
It follows LinBPQ's own
[applications interface](https://www.cantab.net/users/john.wiseman/Documents/LinBPQ%20Applications%20Interface.html)
page, which starts programs through inetd. LinBPQ sends the caller's call sign
as the first line unless `NOCALL` is set, so use `--callsign-first`.

In `bpq32.cfg`, give the Telnet port a `CMDPORT` line and add an application
line. Here the Telnet port is port 2, and `HOST 0` is the first port in
`CMDPORT`. The `S` returns the caller to the node afterward.

    PORT
     PORTNUM=2
     ID=Telnet
     DRIVER=Telnet
     CONFIG
     TCPPORT=8010
     CMDPORT 63010
     MAXSESSIONS=10
     USER=yourname,yourpassword,YOURCALL
    ENDPORT

    APPLICATION 1,CALL,C 2 HOST 0 S

`/etc/services`:

    callsign    63010/tcp

`/etc/inetd.conf` (one line; `linbpq` is the user LinBPQ runs as):

    127.0.0.1:callsign stream tcp nowait linbpq /usr/bin/java java -Xmx64m -jar /opt/callsign/callsign-lookup.jar --data /var/lib/callsign door --callsign-first --width 40

Then restart inetd and LinBPQ. A caller types `CALL` at the node. Leave out
`--width 40` if your callers have 80 column screens.

The `127.0.0.1:` in front keeps other machines from reaching the door directly.
It is the form openbsd-inetd takes; check yours if you use another inetd.

## Exit codes

| Code | Meaning |
|---|---|
| 0 | Done; a search found something; an update had nothing to do |
| 1 | No match, or a search that could not be run as typed |
| 2 | Wrong command line |
| 3 | No database yet |
| 4 | Update failed (old data kept), or a file error |
| 5 | Another update is running (`--if-due` exits 0 instead) |
| 6 | No schedule was installed |

Command names and exit codes are meant to stay stable.

## Data source

- File: <https://data.fcc.gov/download/pub/uls/complete/l_amat.zip>
  (Universal Licensing System, complete amateur license file).
- Field names and order: FCC "Public Access Database Definitions" (SQL file
  dated 2026-07-07), and "ULS Database Public Access Files" (introduction), from
  <https://www.fcc.gov/wireless/data/public-access-files-database-downloads>.
- Code meanings: FCC `uls_code_definitions` (2024-07-18) and
  `special_cond_code` (2021-03-29).

Every table in the zip is loaded, with the FCC's field names (`HD`, `EN`, `AM`,
...). Records broken across lines are joined. Rows that cannot be read are
counted and reported. A new database is used only if its line counts match the
FCC's counts file, it passes SQLite's integrity check, and it is not much
smaller than the old one.

## Where it runs

The jar carries SQLite for Linux with glibc (x86_64, x86, aarch64, armv6,
armv7, arm, ppc64, riscv64), Linux with musl such as Alpine (x86_64, x86,
aarch64), macOS (x86_64, aarch64), FreeBSD and Windows. It has **no** musl
build for 32-bit ARM, so it will not work on Alpine armv7 or armhf.

Tried with a made-up data file in containers: Alpine x86_64, and 32-bit Debian
i386. 32-bit Alpine was not tried (Alpine 3.21 has no Java 17 package for x86).
ARM, macOS, FreeBSD and Windows were not tried.

The SQLite driver unpacks its library into the Java temporary directory each
time it starts, so that directory must be writable and allow programs to run.
This is the one thing the door writes.

## Tested

- 42 automated tests (`mvn ... package` runs them) with made-up data and a web
  server on the same machine.
- `install-schedule` with real cron in Alpine and Debian containers: added,
  run by cron, removed. The systemd unit files pass `systemd-analyze verify`,
  but no user timer was run. The launchd agent was never loaded on a Mac.
- One real FCC file (dated Dec 27, 2026) on an x86_64 laptop with a slow disk,
  Java 17 in a container held to one processor and 1 GB, `-Xmx256m`: 1,705,824
  licenses, every table loaded with no rows skipped, database 1.24 GB, peak
  memory of the Java process about 250 MB or less. Each kind of search took
  under 2 seconds with the database not yet cached and under 1 second after.
- The LinBPQ setup above, in a container with no network: LinBPQ 6.0.26.1,
  openbsd-inetd, Java 17 and made-up data. One caller came in over AX.25 on a
  simulated radio (two Dire Wolf modems joined by software) and one by telnet.
  The call sign arrived, commands and paging worked at width 40 (and, by
  telnet, 78), `B` returned the caller to the node, and the door process ended
  when the caller disconnected or dropped. LinBPQ turned the line endings into
  what each caller uses (CR on the air, CR LF by telnet).
- Not tested: a live LinBPQ node, a real radio, a screen reader.

## License

BSD 3-Clause (see `LICENSE`). The jar includes sqlite-jdbc; see
`META-INF/THIRD-PARTY` inside it.
