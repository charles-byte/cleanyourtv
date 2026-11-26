package com.gathin.tvhome;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The next F1 race (Jolpica, the Ergast successor), the next MotoGP weekend (motogp.com's public results API,
 * undocumented) and a team's next match (a calendar feed such as FotMob's). No keys. Each source is parsed on its
 * own, so a change in one never breaks the others. Call off the UI thread.
 */
final class SportsFeed {
    private SportsFeed() { }

    // "motogp3" and "team2": cached results from before the calendar-feed and venue fixes are dropped, so both
    // are fetched again.
    static final String F1 = "f1", MOTOGP = "motogp3", TEAM = "team2";

    static final class Session {
        /** "race", "sprint" or "kickoff"; the view picks the words. */
        final String kind;
        final Instant start;
        /** How long the session counts as live after it starts. */
        final Duration live;

        Session(String kind, Instant start, Duration live) {
            this.kind = kind;
            this.start = start;
            this.live = live;
        }
    }

    static final class Event {
        final String title;
        final String detail;
        final List<Session> sessions;

        Event(String title, String detail, List<Session> sessions) {
            this.title = title;
            this.detail = detail;
            this.sessions = sessions;
        }

        /** True once every session has ended: the feed should be asked again. */
        boolean over(Instant now) {
            for (Session s : sessions) if (now.isBefore(s.start.plus(s.live))) return false;
            return true;
        }

        String toJson() {
            try {
                JSONObject o = new JSONObject().put("title", title).put("detail", detail);
                JSONArray a = new JSONArray();
                for (Session s : sessions) {
                    a.put(new JSONObject().put("kind", s.kind).put("start", s.start.toEpochMilli())
                            .put("live", s.live.toMinutes()));
                }
                return o.put("sessions", a).toString();
            } catch (JSONException e) {
                return null;
            }
        }

        static Event fromJson(String s) {
            if (s == null) return null;
            try {
                JSONObject o = new JSONObject(s);
                JSONArray a = o.getJSONArray("sessions");
                List<Session> sessions = new ArrayList<>();
                for (int i = 0; i < a.length(); i++) {
                    JSONObject x = a.getJSONObject(i);
                    sessions.add(new Session(x.getString("kind"), Instant.ofEpochMilli(x.getLong("start")),
                            Duration.ofMinutes(x.getLong("live"))));
                }
                return new Event(o.getString("title"), o.optString("detail", ""), sessions);
            } catch (JSONException e) {
                return null;
            }
        }
    }

    // ---- F1 ---------------------------------------------------------------------------------------------

    static Event f1() throws IOException, JSONException {
        JSONArray races = new JSONObject(Net.get("https://api.jolpi.ca/ergast/f1/current/next.json"))
                .getJSONObject("MRData").getJSONObject("RaceTable").getJSONArray("Races");
        if (races.length() == 0) return null;   // the season is over
        JSONObject race = races.getJSONObject(0);
        List<Session> sessions = new ArrayList<>();
        JSONObject sprint = race.optJSONObject("Sprint");
        if (sprint != null) sessions.add(new Session("sprint", ergastTime(sprint), Duration.ofMinutes(45)));
        sessions.add(new Session("race", ergastTime(race), Duration.ofMinutes(120)));
        JSONObject circuit = race.optJSONObject("Circuit");
        return new Event(race.getString("raceName"), circuit == null ? "" : circuit.optString("circuitName", ""), sessions);
    }

    /** {"date": "2026-11-01", "time": "20:00:00Z"}; no time yet means midday UTC. */
    private static Instant ergastTime(JSONObject o) throws JSONException {
        String date = o.getString("date");
        String time = o.optString("time", "12:00:00Z");
        if (!time.endsWith("Z")) time = time + "Z";
        return Instant.parse(date + "T" + time);
    }

    // ---- MotoGP -----------------------------------------------------------------------------------------

    // motogp.com's own calendar: one request per season, with each session's real UTC offset. (The results API
    // used before had stale session dates - Valencia 2026 carried Portugal's - and stamped local times as UTC.)
    private static final String MOTOGP_CALENDAR = "https://api.motogp.pulselive.com/motogp/v1/events?kind=GP&seasonYear=";
    private static final DateTimeFormatter MOTOGP_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxx");
    private static final Duration MOTOGP_RACE = Duration.ofMinutes(50);

    /** The next MotoGP Grand Prix race, like {@link #f1()}: this season's calendar, or next season's once it is over. */
    static Event motogp() throws IOException, JSONException {
        Instant now = Instant.now();
        int year = LocalDate.now(ZoneOffset.UTC).getYear();
        Event next = nextMotogp(new JSONArray(Net.get(MOTOGP_CALENDAR + year)), now);
        return next != null ? next : nextMotogp(new JSONArray(Net.get(MOTOGP_CALENDAR + (year + 1))), now);
    }

    static Event nextMotogp(JSONArray events, Instant now) {
        Event best = null;
        Instant bestStart = null;
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.optJSONObject(i);
            if (e == null || !"GP".equals(e.optString("kind"))) continue;
            Instant race = motogpRace(e.optJSONArray("broadcasts"));
            if (race == null || !now.isBefore(race.plus(MOTOGP_RACE))) continue;
            if (bestStart != null && !race.isBefore(bestStart)) continue;
            bestStart = race;
            JSONObject circuit = e.optJSONObject("circuit");
            best = new Event(motogpTitle(e.optString("name", "")), circuit == null ? "" : circuit.optString("name", ""),
                    Collections.singletonList(new Session("race", race, MOTOGP_RACE)));
        }
        return best;
    }

    /** The MotoGP class's Grand Prix race (shortname RAC), not the sprint or the Moto2/Moto3 races. */
    private static Instant motogpRace(JSONArray broadcasts) {
        if (broadcasts == null) return null;
        for (int i = 0; i < broadcasts.length(); i++) {
            JSONObject b = broadcasts.optJSONObject(i);
            if (b == null || !"RACE".equals(b.optString("kind")) || !"RAC".equals(b.optString("shortname"))) continue;
            JSONObject category = b.optJSONObject("category");
            if (category == null || !"MGP".equals(category.optString("acronym"))) continue;
            try {
                return OffsetDateTime.parse(b.optString("date_start"), MOTOGP_TIME).toInstant();
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        return null;
    }

    /** "MOTUL GRAND PRIX OF VALENCIA" -> "Grand Prix of Valencia": the sponsor goes. */
    static String motogpTitle(String name) {
        name = name.trim();
        int gp = name.toUpperCase(Locale.ROOT).indexOf("GRAND PRIX");
        return titleCase(gp > 0 ? name.substring(gp) : name);
    }

    /** "GRAND PRIX OF MALAYSIA" -> "Grand Prix of Malaysia"; mixed case is kept. */
    static String titleCase(String s) {
        if (!s.equals(s.toUpperCase(Locale.ROOT))) return s;
        StringBuilder b = new StringBuilder();
        for (String w : s.toLowerCase(Locale.ROOT).split(" ")) {
            if (w.isEmpty()) continue;
            if (b.length() > 0) b.append(' ');
            boolean small = b.length() > 0 && (w.equals("of") || w.equals("de") || w.equals("the"));
            b.append(small ? w : Character.toUpperCase(w.charAt(0)) + w.substring(1));
        }
        return b.toString();
    }

    // ---- a team's calendar ------------------------------------------------------------------------------

    /** The earliest match not yet over in an .ics feed; friendlies are left out. */
    static Event team(String icsUrl, String team) throws IOException {
        return nextMatch(Net.get(icsUrl), team, Instant.now());
    }

    static Event nextMatch(String ics, String team, Instant now) {
        List<String> lines = unfold(ics);
        Map<String, String> ev = null;
        Map<String, String> params = null;
        Event best = null;
        Instant bestStart = null;
        boolean inAlarm = false;
        for (String line : lines) {
            // FotMob nests a reminder in every match whose SUMMARY and DESCRIPTION ("... starting in 15 minutes")
            // would otherwise overwrite the match's own.
            if (line.equals("BEGIN:VALARM")) inAlarm = true;
            if (inAlarm) {
                if (line.equals("END:VALARM")) inAlarm = false;
                continue;
            }
            if (line.equals("BEGIN:VEVENT")) {
                ev = new HashMap<>();
                params = new HashMap<>();
                continue;
            }
            if (line.equals("END:VEVENT") && ev != null) {
                Instant start = icsTime(ev.get("DTSTART"), params.get("DTSTART"));
                String summary = unescape(ev.getOrDefault("SUMMARY", ""));
                String description = unescape(ev.getOrDefault("DESCRIPTION", ""));
                boolean friendly = (summary + " " + description).toLowerCase(Locale.ROOT).contains("friendl");
                Duration live = Duration.ofMinutes(115);
                if (start != null && !friendly && now.isBefore(start.plus(live))
                        && (bestStart == null || start.isBefore(bestStart))) {
                    bestStart = start;
                    // The venue: LOCATION is "Old Trafford, Sir Matt Busby Way, Manchester, GBR".
                    String venue = unescape(ev.getOrDefault("LOCATION", ""));
                    int comma = venue.indexOf(',');
                    if (comma >= 0) venue = venue.substring(0, comma).trim();
                    best = new Event(matchTitle(summary, team), venue,
                            Collections.singletonList(new Session("kickoff", start, live)));
                }
                ev = null;
                continue;
            }
            if (ev == null) continue;
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String head = line.substring(0, colon);
            String value = line.substring(colon + 1);
            int semi = head.indexOf(';');
            String name = (semi < 0 ? head : head.substring(0, semi)).toUpperCase(Locale.ROOT);
            ev.put(name, value);
            params.put(name, semi < 0 ? "" : head.substring(semi + 1));
        }
        return best;
    }

    /** RFC 5545 line folding: a line starting with a space or tab continues the one before. */
    private static List<String> unfold(String ics) {
        List<String> out = new ArrayList<>();
        for (String raw : ics.split("\r?\n")) {
            if ((raw.startsWith(" ") || raw.startsWith("\t")) && !out.isEmpty()) {
                out.set(out.size() - 1, out.get(out.size() - 1) + raw.substring(1));
            } else {
                out.add(raw);
            }
        }
        return out;
    }

    private static final DateTimeFormatter ICS_LOCAL = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss");
    private static final DateTimeFormatter ICS_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** "20261025T160000Z" (UTC), "20261025T160000" with TZID=Europe/London, or a bare date. */
    static Instant icsTime(String value, String params) {
        if (value == null) return null;
        value = value.trim();
        try {
            if (value.endsWith("Z")) {
                return LocalDateTime.parse(value.substring(0, value.length() - 1), ICS_LOCAL).toInstant(ZoneOffset.UTC);
            }
            ZoneId zone = ZoneId.systemDefault();
            if (params != null) {
                for (String p : params.split(";")) {
                    if (p.toUpperCase(Locale.ROOT).startsWith("TZID=")) zone = ZoneId.of(p.substring(5).replace("\"", ""));
                }
            }
            if (value.length() == 8) return LocalDate.parse(value, ICS_DATE).atStartOfDay(zone).toInstant();
            return LocalDateTime.parse(value, ICS_LOCAL).atZone(zone).toInstant();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String unescape(String s) {
        return s.replace("\\n", "\n").replace("\\N", "\n").replace("\\,", ",").replace("\\;", ";").replace("\\\\", "\\").trim();
    }

    /** "Manchester United - Chelsea" -> "Man Utd Vs Chelsea", with the team's short name. */
    static String matchTitle(String summary, String team) {
        String t = summary.replace(" - ", " Vs ").replace(" vs. ", " Vs ").replace(" vs ", " Vs ");
        if (!team.isEmpty()) t = t.replace("Manchester United", team).replace("Manchester Utd", team);
        return t.trim();
    }
}
