package com.mihir.tvhome;

import android.util.JsonReader;
import android.util.Log;
import android.util.JsonToken;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * Your live fantasy matchups from Sleeper's public API, with game clocks from ESPN's public NFL
 * scoreboard: both scores, live projections in each league's own scoring, starters left to play,
 * a rough win chance, and touchdowns as they happen. No account or key needed, only a username.
 *
 * Not thread-safe: FantasyService calls everything from its one worker thread.
 */
final class FantasyData {

    static final String SLEEPER = "https://api.sleeper.app/v1";
    // Stat keys that count a touchdown, for telling a TD apart from a big gain.
    static final String[] TD_KEYS = {"pass_td", "rush_td", "rec_td", "def_td", "def_st_td", "st_td",
            "kr_td", "pr_td", "fum_rec_td"};

    static final class Starter {
        String id, name = "", position = "", team = "", injury = "";
        double points;
        int touchdowns = -1; // -1 until first looked up
    }

    static final class Side {
        String name, record = "";
        String warning; // your side only: the worst lineup problem before kickoff, or null
        double points, projected;
        int toPlay, playing;
        final List<Starter> starters = new ArrayList<>();
    }

    static final class League {
        String id, name;
        boolean espn;
        int rosterId;
        JSONObject scoring;
        double recPoints;
        final Map<Integer, String> teamNames = new HashMap<>();
        final Map<Integer, String> records = new HashMap<>(); // "5-2", or "5-2-1" with ties
        Side me, them; // null on a bye week
        boolean live, done;
        long nextKickoff;
        int winChance;
    }

    static final class Game {
        String state = "pre"; // pre, in, post
        int period;
        double clock;
        long kickoff;

        /** Share of the game still to play, 0..1. */
        double remaining() {
            if ("pre".equals(state)) return 1;
            if ("post".equals(state) || period > 4) return 0;
            return Math.max(0, Math.min(1, ((4 - period) * 900 + clock) / 3600));
        }
    }

    static final class Touchdown {
        final String leagueId, league, player;
        final double gained;
        final boolean mine;
        Touchdown(League l, String player, double gained, boolean mine) {
            this.leagueId = l.id; this.league = l.name; this.player = player; this.gained = gained; this.mine = mine;
        }
    }

    final List<League> leagues = new ArrayList<>();
    private final String username;
    private String userId, season;
    int week;
    private long leaguesAt, gamesAt, projectionsAt;
    private final Map<String, Game> games = new HashMap<>();
    private final Map<String, Map<String, Double>> projections = new HashMap<>();
    private final Map<String, String[]> players = new HashMap<>(); // id -> {name, position, team}

    // ESPN private league: league id plus the two login cookies, or empty.
    private final String espnLeague, espnCookie, espnSwid;
    private int espnTeamId, espnMatchupId, espnScoringPeriod, espnStarterSlots;

    FantasyData(String username, String espnLeague, String espnS2, String espnSwid) {
        this.username = username;
        this.espnLeague = espnLeague;
        this.espnSwid = espnSwid;
        this.espnCookie = "espn_s2=" + espnS2 + "; SWID=" + espnSwid;
    }

    // ---------------------------------------------------------------- refresh

    /** One polling pass. Returns the touchdowns scored since the last pass. */
    List<Touchdown> refresh() throws IOException, JSONException {
        long now = System.currentTimeMillis();
        if (now - leaguesAt > 6 * HOUR) loadLeagues();
        boolean live = false;
        long kickoff = Long.MAX_VALUE;
        for (League l : leagues) {
            live |= l.live;
            if (l.nextKickoff > 0) kickoff = Math.min(kickoff, l.nextKickoff);
        }
        // Clocks every minute while live and every 5 in the hour before kickoff; projections (which
        // carry injury news) every 90 minutes on game days. Quiet days stay quiet.
        boolean nearKickoff = kickoff - now < HOUR, gameDay = live || kickoff - now < 24 * HOUR;
        if (now - gamesAt > (live ? MINUTE : nearKickoff ? 5 * MINUTE : 2 * HOUR)) loadGames();
        List<Touchdown> tds = new ArrayList<>();
        for (League l : leagues) {
            if (!l.espn) loadMatchup(l, tds);
            else try {
                loadEspnMatchup(l, tds);
            } catch (IOException | JSONException e) { // keep the last ESPN score; Sleeper carries on
                Log.w("tvhome-fantasy", "ESPN update failed (login cookies expired?): " + e.getMessage());
            }
        }
        if (now - projectionsAt > (gameDay ? 90 * MINUTE : 12 * HOUR) || missingProjections()) {
            loadProjections();
            for (League l : leagues) if (!l.espn) loadMatchup(l, null); // recompute with the new projections
        }
        return tds;
    }

    /** How long to wait before the next pass: fast while games are live, otherwise until near kickoff. */
    long nextDelay() {
        long now = System.currentTimeMillis(), kickoff = Long.MAX_VALUE;
        for (League l : leagues) {
            if (l.live) return 30 * SECOND;
            if (l.nextKickoff > 0) kickoff = Math.min(kickoff, l.nextKickoff);
        }
        if (kickoff == Long.MAX_VALUE) return 30 * MINUTE;
        return Math.max(MINUTE, Math.min(30 * MINUTE, kickoff - now - 10 * MINUTE));
    }

    private void loadLeagues() throws IOException, JSONException {
        JSONObject state = new JSONObject(get(SLEEPER + "/state/nfl"));
        season = state.getString("season");
        week = state.optInt("display_week", state.optInt("week"));
        Map<String, League> old = new HashMap<>();
        for (League l : leagues) old.put(l.id, l);
        leagues.clear();
        if (!username.isEmpty()) loadSleeperLeagues(old);
        if (!espnLeague.isEmpty()) {
            try {
                leagues.add(loadEspnLeague(old.get("espn-" + espnLeague)));
            } catch (IOException | JSONException e) {
                Log.w("tvhome-fantasy", "ESPN league failed to load (login cookies expired?): " + e.getMessage());
            }
        }
        leaguesAt = System.currentTimeMillis();
    }

    private void loadSleeperLeagues(Map<String, League> old) throws IOException, JSONException {
        if (userId == null) userId = new JSONObject(get(SLEEPER + "/user/" + username)).getString("user_id");
        JSONArray list = new JSONArray(get(SLEEPER + "/user/" + userId + "/leagues/nfl/" + season));
        for (int i = 0; i < list.length(); i++) {
            JSONObject j = list.getJSONObject(i);
            League l = old.containsKey(j.getString("league_id")) ? old.get(j.getString("league_id")) : new League();
            l.id = j.getString("league_id");
            l.name = j.optString("name", "League").trim();
            l.scoring = j.optJSONObject("scoring_settings");
            l.recPoints = l.scoring == null ? 0 : l.scoring.optDouble("rec", 0);

            Map<String, String> owners = new HashMap<>();
            JSONArray users = new JSONArray(get(SLEEPER + "/league/" + l.id + "/users"));
            for (int u = 0; u < users.length(); u++) {
                JSONObject user = users.getJSONObject(u);
                JSONObject meta = user.optJSONObject("metadata");
                String team = meta == null ? "" : meta.optString("team_name", "");
                owners.put(user.getString("user_id"), team.isEmpty() ? user.optString("display_name", "Opponent") : team);
            }
            JSONArray rosters = new JSONArray(get(SLEEPER + "/league/" + l.id + "/rosters"));
            for (int r = 0; r < rosters.length(); r++) {
                JSONObject roster = rosters.getJSONObject(r);
                int rid = roster.getInt("roster_id");
                String owner = roster.optString("owner_id", "");
                l.teamNames.put(rid, owners.containsKey(owner) ? owners.get(owner) : "Team " + rid);
                JSONObject record = roster.optJSONObject("settings");
                if (record != null) {
                    int ties = record.optInt("ties");
                    l.records.put(rid, record.optInt("wins") + "-" + record.optInt("losses") + (ties > 0 ? "-" + ties : ""));
                }
                JSONArray co = roster.optJSONArray("co_owners");
                boolean coOwner = false;
                for (int c = 0; co != null && c < co.length(); c++) coOwner |= userId.equals(co.optString(c));
                if (userId.equals(owner) || coOwner) l.rosterId = rid;
            }
            if (l.rosterId > 0) leagues.add(l);
        }
    }

    private void loadGames() throws IOException, JSONException {
        JSONObject board = new JSONObject(get("https://site.api.espn.com/apis/site/v2/sports/football/nfl/scoreboard"
                + "?seasontype=2&dates=" + season + "&week=" + week));
        JSONArray events = board.getJSONArray("events");
        games.clear();
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.getJSONObject(i), status = e.getJSONObject("status");
            Game g = new Game();
            g.state = status.getJSONObject("type").optString("state", "pre");
            g.period = status.optInt("period");
            g.clock = status.optDouble("clock", 0);
            g.kickoff = parseTime(e.optString("date"));
            JSONArray teams = e.getJSONArray("competitions").getJSONObject(0).getJSONArray("competitors");
            for (int t = 0; t < teams.length(); t++) {
                String abbr = teams.getJSONObject(t).getJSONObject("team").optString("abbreviation");
                games.put("WSH".equals(abbr) ? "WAS" : abbr, g); // Sleeper says WAS, ESPN says WSH
            }
        }
        gamesAt = System.currentTimeMillis();
    }

    /** This week's matchup for one league; with tds non-null, also spots new touchdowns. */
    private void loadMatchup(League l, List<Touchdown> tds) throws IOException, JSONException {
        JSONArray all = new JSONArray(get(SLEEPER + "/league/" + l.id + "/matchups/" + week));
        JSONObject mine = null, theirs = null;
        for (int i = 0; i < all.length(); i++) if (all.getJSONObject(i).optInt("roster_id") == l.rosterId) mine = all.getJSONObject(i);
        for (int i = 0; mine != null && i < all.length(); i++) {
            JSONObject m = all.getJSONObject(i);
            if (m != mine && !m.isNull("matchup_id") && m.optInt("matchup_id") == mine.optInt("matchup_id")) theirs = m;
        }
        if (mine == null || theirs == null || mine.isNull("matchup_id")) { l.me = l.them = null; l.live = false; return; }

        l.me = side(l, mine, "You", l.me, tds, true);
        l.them = side(l, theirs, l.teamNames.get(theirs.optInt("roster_id")), l.them, tds, false);
        l.me.record = l.records.containsKey(l.rosterId) ? l.records.get(l.rosterId) : "";
        l.them.record = l.records.containsKey(theirs.optInt("roster_id")) ? l.records.get(theirs.optInt("roster_id")) : "";
        double variance = summarize(l);
        double margin = l.me.projected - l.them.projected;
        l.winChance = variance < 0.01 ? (margin > 0 ? 100 : margin < 0 ? 0 : 50)
                : (int) Math.round(100 * normalCdf(margin / Math.sqrt(variance)));
    }

    /**
     * Sets live, done and next kickoff from the NFL games of both lineups. Returns the variance of
     * the points still to come (for a win chance), counting each remaining projection as ±60%.
     */
    private double summarize(League l) {
        l.live = false;
        boolean allOver = true, anyGame = false;
        l.nextKickoff = 0;
        double variance = 0;
        for (Side s : new Side[]{l.me, l.them}) for (Starter st : s.starters) {
            Game g = games.get(st.team);
            if (g == null) continue;
            anyGame = true;
            l.live |= "in".equals(g.state);
            allOver &= "post".equals(g.state);
            if ("pre".equals(g.state) && (l.nextKickoff == 0 || g.kickoff < l.nextKickoff)) l.nextKickoff = g.kickoff;
            if (l.espn) continue; // ESPN supplies its own win probability
            double left = projection(l, st.id, st.position) * g.remaining() * 0.6;
            variance += left * left;
        }
        l.done = anyGame && allOver; // no games found means the scoreboard didn't load, not that the week is over
        return variance;
    }

    private Side side(League l, JSONObject m, String name, Side before, List<Touchdown> tds, boolean mine)
            throws IOException, JSONException {
        Map<String, Starter> previous = new HashMap<>();
        if (before != null) for (Starter s : before.starters) previous.put(s.id, s);
        Side side = new Side();
        side.name = name;
        side.points = m.optDouble("points", 0);
        JSONArray ids = m.optJSONArray("starters"), pts = m.optJSONArray("starters_points");
        // Lineup problems on your side, worst first: {rank, text}.
        List<Object[]> problems = new ArrayList<>();
        for (int i = 0; ids != null && i < ids.length(); i++) {
            String id = ids.optString(i);
            if (id.isEmpty() || "0".equals(id)) {
                if (mine) problems.add(new Object[]{5, "Empty lineup slot"});
                continue;
            }
            Starter st = new Starter();
            st.id = id;
            st.points = pts == null ? 0 : pts.optDouble(i, 0);
            String[] info = players.get(id);
            if (info != null) { st.name = info[0]; st.position = info[1]; st.team = info[2]; st.injury = info[3]; }
            if (mine) {
                Object[] problem = lineupProblem(st);
                if (problem != null) problems.add(problem);
            }
            Starter was = previous.get(id);
            if (was != null) st.touchdowns = was.touchdowns;
            Game g = games.get(st.team);
            if (tds != null && g != null && !"pre".equals(g.state)) {
                // Any touchdown is worth 4+ points, so only a jump that big is worth a stats lookup;
                // the first lookup per player just records how many they already have.
                boolean jumped = was != null && st.points - was.points >= 3.5;
                if (jumped || (st.touchdowns < 0 && st.points != 0)) {
                    int now = touchdowns(id);
                    if (now >= 0) {
                        if (jumped && st.touchdowns >= 0 && now > st.touchdowns) {
                            tds.add(new Touchdown(l, st.name.isEmpty() ? "Touchdown" : st.name, st.points - was.points, mine));
                        }
                        st.touchdowns = now;
                    }
                }
            }
            double left = g == null ? 0 : projection(l, id, st.position) * g.remaining();
            side.projected += st.points + left;
            if (g != null && "pre".equals(g.state)) side.toPlay++;
            if (g != null && "in".equals(g.state)) side.playing++;
            side.starters.add(st);
        }
        side.warning = worst(problems);
        return side;
    }

    /** The worst of a lineup's problems, plus how many others there are; null if none. */
    private static String worst(List<Object[]> problems) {
        if (problems.isEmpty()) return null;
        Object[] worst = problems.get(0);
        for (Object[] p : problems) if ((int) p[0] > (int) worst[0]) worst = p;
        return worst[1] + (problems.size() > 1 ? "  +" + (problems.size() - 1) + " more" : "");
    }

    /**
     * What to fix about one of your starters before kickoff, as {rank, text} (higher rank = worse),
     * or null. Nothing once their game has started: it's too late to swap them by then.
     */
    private Object[] lineupProblem(Starter st) {
        if (st.team.isEmpty()) return null; // no player details yet
        Game g = games.get(st.team);
        String who = st.name.isEmpty() ? "A starter" : st.name;
        if (g == null) return games.isEmpty() ? null : new Object[]{4, who + "  on bye"};
        if (!"pre".equals(g.state)) return null;
        switch (st.injury) {
            case "Out": case "IR": case "PUP": case "NA": return new Object[]{4, who + "  " + st.injury};
            case "Sus": return new Object[]{4, who + "  Suspended"};
            case "Doubtful": return new Object[]{3, who + "  Doubtful"};
            case "Questionable": return new Object[]{2, who + "  Questionable"};
            default: return null;
        }
    }

    /** A player's touchdowns so far this week (Sleeper's per-player stats, about 6 KB), or -1 if unavailable. */
    private int touchdowns(String id) {
        try {
            JSONObject weeks = new JSONObject(get("https://api.sleeper.com/stats/nfl/player/" + id
                    + "?season_type=regular&season=" + season + "&grouping=week"));
            JSONObject wk = weeks.optJSONObject(String.valueOf(week));
            JSONObject stats = wk == null ? null : wk.optJSONObject("stats");
            int n = 0;
            for (String k : TD_KEYS) n += stats == null ? 0 : (int) Math.round(stats.optDouble(k, 0));
            return n;
        } catch (IOException | JSONException e) {
            return -1;
        }
    }

    /** Full-game projection in this league's scoring (kickers use Sleeper's own, which models distances). */
    private double projection(League l, String id, String position) {
        Map<String, Double> stats = projections.get(id);
        if (stats == null) return 0;
        if ("K".equals(position) || l.scoring == null) {
            String key = l.recPoints >= 1 ? "pts_ppr" : l.recPoints > 0 ? "pts_half_ppr" : "pts_std";
            Double p = stats.get(key);
            return p == null ? 0 : p;
        }
        double total = 0;
        for (Map.Entry<String, Double> e : stats.entrySet()) total += e.getValue() * l.scoring.optDouble(e.getKey(), 0);
        return total;
    }

    private boolean missingProjections() {
        for (League l : leagues) if (!l.espn) for (Side s : new Side[]{l.me, l.them}) {
            if (s != null) for (Starter st : s.starters) if (!players.containsKey(st.id)) return true;
        }
        return false;
    }

    /** This week's projections for every starter in your matchups, streamed out of Sleeper's 2 MB list. */
    private void loadProjections() throws IOException {
        Set<String> wanted = new HashSet<>();
        for (League l : leagues) if (!l.espn) for (Side s : new Side[]{l.me, l.them}) {
            if (s != null) for (Starter st : s.starters) wanted.add(st.id);
        }
        HttpURLConnection c = open("https://api.sleeper.app/projections/nfl/" + season + "/" + week
                + "?season_type=regular&position%5B%5D=QB&position%5B%5D=RB&position%5B%5D=WR"
                + "&position%5B%5D=TE&position%5B%5D=K&position%5B%5D=DEF");
        try (JsonReader r = new JsonReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            r.beginArray();
            while (r.hasNext()) {
                String id = null, first = "", last = "", position = "", team = "", injury = "";
                Map<String, Double> stats = new HashMap<>();
                r.beginObject();
                while (r.hasNext()) {
                    String key = r.nextName();
                    if ("player_id".equals(key) && r.peek() == JsonToken.STRING) id = r.nextString();
                    else if ("team".equals(key) && r.peek() == JsonToken.STRING) team = r.nextString();
                    else if ("stats".equals(key) && r.peek() == JsonToken.BEGIN_OBJECT) {
                        r.beginObject();
                        while (r.hasNext()) {
                            String stat = r.nextName();
                            if (r.peek() == JsonToken.NUMBER) stats.put(stat, r.nextDouble()); else r.skipValue();
                        }
                        r.endObject();
                    } else if ("player".equals(key) && r.peek() == JsonToken.BEGIN_OBJECT) {
                        r.beginObject();
                        while (r.hasNext()) {
                            String field = r.nextName();
                            if (r.peek() != JsonToken.STRING) { r.skipValue(); continue; }
                            String v = r.nextString();
                            if ("first_name".equals(field)) first = v;
                            else if ("last_name".equals(field)) last = v;
                            else if ("injury_status".equals(field)) injury = v;
                            else if ("position".equals(field)) position = v;
                            else if ("team".equals(field) && team.isEmpty()) team = v;
                        }
                        r.endObject();
                    } else r.skipValue();
                }
                r.endObject();
                if (id == null || !wanted.contains(id)) continue;
                projections.put(id, stats);
                String name = "DEF".equals(position) ? last + " D/ST"
                        : first.isEmpty() ? last : first.charAt(0) + ". " + last;
                players.put(id, new String[]{name, position, team, injury});
            }
            r.endArray();
        } finally {
            c.disconnect();
        }
        // Starters Sleeper has no projection for (injured, on a bye) still count as looked up.
        for (String id : wanted) if (!players.containsKey(id)) players.put(id, new String[]{"", "", "", ""});
        projectionsAt = System.currentTimeMillis();
    }


    // ---------------------------------------------------------------- ESPN private league

    // ESPN's numbers for NFL teams, as the scoreboard's abbreviations (Washington as Sleeper's WAS).
    private static final Map<Integer, String> ESPN_TEAMS = new HashMap<>();
    static {
        String[] t = {"", "ATL", "BUF", "CHI", "CIN", "CLE", "DAL", "DEN", "DET", "GB", "TEN", "IND", "KC", "LV", "LAR",
                "MIA", "MIN", "NE", "NO", "NYG", "NYJ", "PHI", "ARI", "PIT", "LAC", "SF", "SEA", "TB", "WAS", "CAR", "JAX"};
        for (int i = 1; i < t.length; i++) ESPN_TEAMS.put(i, t[i]);
        ESPN_TEAMS.put(33, "BAL");
        ESPN_TEAMS.put(34, "HOU");
    }
    // ESPN stat numbers that count touchdowns: passing, rushing, receiving, kick/punt return, D/ST total.
    private static final String[] ESPN_TD_STATS = {"4", "25", "43", "101", "102", "105"};
    private static final int ESPN_BENCH = 20, ESPN_IR = 21;

    private String espnGet(String query, String filter) throws IOException {
        return read(open("https://lm-api-reads.fantasy.espn.com/apis/v3/games/ffl/seasons/" + season
                + "/segments/0/leagues/" + espnLeague + query, espnCookie, filter));
    }

    /** League name, teams and records, your team, and this week's matchup id. */
    private League loadEspnLeague(League old) throws IOException, JSONException {
        JSONObject j = new JSONObject(espnGet("?view=mSettings&view=mTeam&view=mStatus", null));
        League l = old != null ? old : new League();
        l.espn = true;
        l.id = "espn-" + espnLeague;
        JSONObject settings = j.getJSONObject("settings");
        l.name = settings.optString("name", "ESPN").trim();
        int period = j.getJSONObject("status").optInt("currentMatchupPeriod");
        espnScoringPeriod = j.optInt("scoringPeriodId", period);

        JSONArray teams = j.getJSONArray("teams");
        for (int i = 0; i < teams.length(); i++) {
            JSONObject t = teams.getJSONObject(i);
            int id = t.getInt("id");
            String name = t.optString("name", (t.optString("location") + " " + t.optString("nickname")).trim());
            l.teamNames.put(id, name);
            JSONObject overall = t.optJSONObject("record") == null ? null : t.getJSONObject("record").optJSONObject("overall");
            if (overall != null) {
                int ties = overall.optInt("ties");
                l.records.put(id, overall.optInt("wins") + "-" + overall.optInt("losses") + (ties > 0 ? "-" + ties : ""));
            }
            JSONArray owners = t.optJSONArray("owners");
            for (int o = 0; owners != null && o < owners.length(); o++) if (espnSwid.equals(owners.optString(o))) espnTeamId = id;
        }
        l.rosterId = espnTeamId;

        // How many starting spots the lineup has, to spot an empty one.
        espnStarterSlots = 0;
        JSONObject counts = settings.optJSONObject("rosterSettings") == null ? null
                : settings.getJSONObject("rosterSettings").optJSONObject("lineupSlotCounts");
        if (counts != null) for (java.util.Iterator<String> it = counts.keys(); it.hasNext(); ) {
            String slot = it.next();
            int slotId = Integer.parseInt(slot);
            if (slotId != ESPN_BENCH && slotId != ESPN_IR) espnStarterSlots += counts.optInt(slot);
        }

        espnMatchupId = 0;
        JSONArray schedule = new JSONObject(espnGet("?view=mMatchupScore",
                "{\"schedule\":{\"filterMatchupPeriodIds\":{\"value\":[" + period + "]}}}")).getJSONArray("schedule");
        for (int i = 0; i < schedule.length(); i++) {
            JSONObject m = schedule.getJSONObject(i);
            JSONObject home = m.optJSONObject("home"), away = m.optJSONObject("away");
            if ((home != null && home.optInt("teamId") == espnTeamId) || (away != null && away.optInt("teamId") == espnTeamId)) {
                espnMatchupId = m.getInt("id");
            }
        }
        return l;
    }

    /** Just your matchup's box score (about 64 KB): ESPN's own live points, projections and win chance. */
    private void loadEspnMatchup(League l, List<Touchdown> tds) throws IOException, JSONException {
        if (espnMatchupId == 0) { l.me = l.them = null; l.live = false; return; }
        JSONArray schedule = new JSONObject(espnGet("?view=mMatchupScore&view=mBoxscore&scoringPeriodId=" + espnScoringPeriod,
                "{\"schedule\":{\"filterIds\":{\"value\":[" + espnMatchupId + "]}}}")).getJSONArray("schedule");
        JSONObject m = schedule.length() == 0 ? null : schedule.getJSONObject(0);
        JSONObject home = m == null ? null : m.optJSONObject("home"), away = m == null ? null : m.optJSONObject("away");
        if (home == null || away == null) { l.me = l.them = null; l.live = false; return; }
        boolean homeIsMine = home.optInt("teamId") == espnTeamId;
        JSONObject mine = homeIsMine ? home : away, theirs = homeIsMine ? away : home;

        l.me = espnSide(l, mine, "You", l.me, tds, true);
        l.them = espnSide(l, theirs, l.teamNames.get(theirs.optInt("teamId")), l.them, tds, false);
        l.me.record = l.records.containsKey(espnTeamId) ? l.records.get(espnTeamId) : "";
        l.them.record = l.records.containsKey(theirs.optInt("teamId")) ? l.records.get(theirs.optInt("teamId")) : "";
        summarize(l);
        l.winChance = (int) Math.round(100 * mine.optDouble("winProbability", 0.5));
    }

    private Side espnSide(League l, JSONObject team, String name, Side before, List<Touchdown> tds, boolean mine)
            throws JSONException {
        Map<String, Starter> previous = new HashMap<>();
        if (before != null) for (Starter s : before.starters) previous.put(s.id, s);
        Side side = new Side();
        side.name = name;
        side.points = team.optDouble("totalPointsLive", team.optDouble("totalPoints", 0));
        side.projected = team.optDouble("totalProjectedPointsLive", team.optDouble("totalProjectedPoints", side.points));
        JSONObject roster = team.optJSONObject("rosterForCurrentScoringPeriod");
        JSONArray entries = roster == null ? null : roster.optJSONArray("entries");
        List<Object[]> problems = new ArrayList<>();
        for (int i = 0; entries != null && i < entries.length(); i++) {
            JSONObject e = entries.getJSONObject(i);
            int slot = e.optInt("lineupSlotId");
            if (slot == ESPN_BENCH || slot == ESPN_IR) continue;
            JSONObject pool = e.getJSONObject("playerPoolEntry"), p = pool.getJSONObject("player");
            Starter st = new Starter();
            st.id = "espn-" + p.optInt("id");
            String full = p.optString("fullName");
            int space = full.indexOf(' ');
            st.name = full.endsWith("D/ST") || space < 1 ? full : full.charAt(0) + ". " + full.substring(space + 1);
            st.team = ESPN_TEAMS.containsKey(p.optInt("proTeamId")) ? ESPN_TEAMS.get(p.optInt("proTeamId")) : "";
            String injury = p.optString("injuryStatus", "");
            st.injury = "OUT".equals(injury) ? "Out" : "INJURY_RESERVE".equals(injury) ? "IR" : "SUSPENSION".equals(injury) ? "Sus"
                    : "DOUBTFUL".equals(injury) ? "Doubtful" : "QUESTIONABLE".equals(injury) ? "Questionable" : "";
            st.points = pool.optDouble("appliedStatTotal", 0);
            // ESPN includes the player's stats in the box score, so touchdowns cost no extra request.
            st.touchdowns = 0;
            JSONArray stats = p.optJSONArray("stats");
            for (int s = 0; stats != null && s < stats.length(); s++) {
                JSONObject row = stats.getJSONObject(s);
                if (row.optInt("statSourceId", -1) != 0 || row.optInt("scoringPeriodId") != espnScoringPeriod) continue;
                JSONObject values = row.optJSONObject("stats");
                for (String k : ESPN_TD_STATS) st.touchdowns += values == null ? 0 : (int) Math.round(values.optDouble(k, 0));
            }
            Starter was = previous.get(st.id);
            if (tds != null && was != null && st.touchdowns > was.touchdowns) {
                tds.add(new Touchdown(l, st.name, st.points - was.points, mine));
            }
            Game g = games.get(st.team);
            if (g != null && "pre".equals(g.state)) side.toPlay++;
            if (g != null && "in".equals(g.state)) side.playing++;
            if (mine) {
                Object[] problem = lineupProblem(st);
                if (problem != null) problems.add(problem);
            }
            side.starters.add(st);
        }
        if (mine) for (int i = side.starters.size(); i < espnStarterSlots; i++) problems.add(new Object[]{5, "Empty lineup slot"});
        if (mine) side.warning = worst(problems);
        return side;
    }

    // ---------------------------------------------------------------- helpers

    static final long SECOND = 1000, MINUTE = 60 * SECOND, HOUR = 60 * MINUTE;

    private static HttpURLConnection open(String url) throws IOException {
        return open(url, null, null);
    }

    private static HttpURLConnection open(String url, String cookie, String filter) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(30_000);
        c.setRequestProperty("User-Agent", "tvhome");
        if (cookie != null) c.setRequestProperty("Cookie", cookie);
        if (filter != null) c.setRequestProperty("x-fantasy-filter", filter);
        if (c.getResponseCode() != 200) {
            c.disconnect();
            throw new IOException(url + " -> HTTP " + c.getResponseCode());
        }
        return c;
    }

    private static String get(String url) throws IOException {
        return read(open(url));
    }

    private static String read(HttpURLConnection c) throws IOException {
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private static long parseTime(String iso) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        try {
            return f.parse(iso).getTime();
        } catch (ParseException | NullPointerException e) {
            return 0;
        }
    }

    /** Standard normal CDF (Abramowitz & Stegun 7.1.26). */
    private static double normalCdf(double z) {
        double t = 1 / (1 + 0.3275911 * Math.abs(z) / Math.sqrt(2));
        double erf = 1 - t * (0.254829592 + t * (-0.284496736 + t * (1.421413741 + t * (-1.453152027 + t * 1.061405429))))
                * Math.exp(-z * z / 2);
        return z >= 0 ? (1 + erf) / 2 : (1 - erf) / 2;
    }
}
