package opendota;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

class ParsedData {
    public Integer version = 22;
    public Long match_id = 0L;
    public List<Teamfight> teamfights = new ArrayList<>();
    public List<Pause> pauses = new ArrayList<>();
    public List<Entry> objectives = new ArrayList<>();
    public List<Entry> chat = new ArrayList<>();
    public List<Integer> radiant_gold_adv = new ArrayList<>();
    public List<Integer> radiant_xp_adv = new ArrayList<>();
    public Map<String, Integer> cosmetics = new HashMap<>();
    public List<Object> draft_timings = new ArrayList<>();
    public List<PlayerData> players = new ArrayList<>();

    public ParsedData() {
        for (int i = 0; i < 10; i++) {
            this.players.add(new PlayerData());
        }
    }
}

class PlayerData {
    public Integer player_slot = 0;
    public Integer obs_placed = 0;
    public Integer sen_placed = 0;
    public Integer creeps_stacked = 0;
    public Integer camps_stacked = 0;
    public Integer rune_pickups = 0;
    public Integer firstblood_claimed = 0;
    public Float teamfight_participation = 0.0f;
    public Integer towers_killed = 0;
    public Integer roshans_killed = 0;
    public Integer observers_placed = 0;
    public Float stuns = 0.0f;
    public Map<String, Integer> performance_others;
    public Entry max_hero_hit = new Entry();
    public List<Integer> times = new ArrayList<>();
    public List<Integer> gold_t = new ArrayList<>();
    public List<Integer> lh_t = new ArrayList<>();
    public List<Integer> dn_t = new ArrayList<>();
    public List<Integer> xp_t = new ArrayList<>();
    public List<Integer> networth_t = new ArrayList<>();
    public List<Integer> camps_stacked_t = new ArrayList<>();
    public List<Integer> tower_damage_t = new ArrayList<>();
    public List<Integer> hero_damage_t = new ArrayList<>();
    public List<Integer> hero_healing_t = new ArrayList<>();
    public List<Entry> obs_log = new ArrayList<>();
    public List<Entry> sen_log = new ArrayList<>();
    public List<Entry> obs_left_log = new ArrayList<>();
    public List<Entry> sen_left_log = new ArrayList<>();
    public List<Map<String, Object>> purchase_log = new ArrayList<>();
    public List<Map<String, Object>> kills_log = new ArrayList<>();
    public List<Map<String, Object>> deaths_log = new ArrayList<>();
    public List<Map<String, Object>> assists_log = new ArrayList<>();
    public List<Entry> buyback_log = new ArrayList<>();
    public List<Map<String, Object>> runes_log = new ArrayList<>();
    public List<Entry> connection_log = new ArrayList<>();
    public Map<String, HashMap<String, Integer>> lane_pos = new HashMap<>();
    public Map<String, HashMap<String, Integer>> obs = new HashMap<>();
    public Map<String, HashMap<String, Integer>> sen = new HashMap<>();
    public Map<String, Integer> actions = new HashMap<>();
    public Map<String, Integer> pings = new HashMap<>();
    public Map<String, Integer> purchase = new HashMap<>();
    public Map<String, Integer> gold_reasons = new HashMap<>();
    public Map<String, Integer> xp_reasons = new HashMap<>();
    public Map<String, Integer> killed = new HashMap<>();
    public Map<String, Integer> item_uses = new HashMap<>();
    public Map<String, Integer> ability_uses = new HashMap<>();
    public Map<String, HashMap<String, Integer>> ability_targets = new HashMap<>();
    public Map<String, HashMap<String, Integer>> damage_targets = new HashMap<>();
    public Map<String, Integer> hero_hits = new HashMap<>();
    public Map<String, Integer> damage = new HashMap<>();
    public Map<String, Integer> damage_taken = new HashMap<>();
    public Map<String, Integer> damage_inflictor = new HashMap<>();
    public Map<String, Integer> runes = new HashMap<>();
    public Map<String, Integer> killed_by = new HashMap<>();
    public Map<String, Integer> kill_streaks = new HashMap<>();
    public Map<String, Integer> multi_kills = new HashMap<>();
    public Map<String, Integer> life_state = new HashMap<>();
    public Map<String, Integer> healing = new HashMap<>();
    public Map<String, Integer> damage_inflictor_received = new HashMap<>();
    public Boolean randomed = false;
    public Boolean repicked = false;
    public Boolean pred_vict = false;
    public List<Map<String, Object>> neutral_tokens_log = new ArrayList<>();
    public List<Map<String, Object>> neutral_item_history = new ArrayList<>();
}

class Metadata {
    public HashMap<String, Integer> hero_to_slot = new HashMap<>();
    public HashMap<Integer, Integer> slot_to_player_slot = new HashMap<>();
    public HashMap<Integer, Integer> hero_id_to_slot = new HashMap<>();
    public HashMap<String, HashMap<String, Integer>> ability_levels = new HashMap<>();
}

class Pause {
    public Integer time;
    public Integer duration;
}

class AllPlayersResult {
    public List<Integer> radiantGoldAdv;
    public List<Integer> radiantXpAdv;
}

class Teamfight {
    public Integer start;
    public Integer end;
    public Integer last_death;
    public Integer deaths;
    public List<TeamfightPlayer> players = new ArrayList<>(10);

    public Teamfight() {
        for (int i = 0; i < 10; i++) {
            this.players.add(new TeamfightPlayer());
        }
    }
}

class TeamfightPlayer {
    public HashMap<String, HashMap<String, Integer>> deaths_pos = new HashMap<>(4);
    public HashMap<String, Integer> ability_uses = new HashMap<>(8);
    public HashMap<String, Integer> ability_targets = new HashMap<>(4);
    public HashMap<String, Integer> item_uses = new HashMap<>(8);
    public HashMap<String, Integer> killed = new HashMap<>(4);
    public Integer deaths = 0;
    public Integer buybacks = 0;
    public Integer damage = 0;
    public Integer healing = 0;
    public Integer gold_delta = 0;
    public Integer xp_delta = 0;
    public Integer xp_start;
    public Integer xp_end;
}

public class CreateParsedDataBlob {

    private static final Gson GSON = new Gson();
    private static final Type COSMETICS_MAP_TYPE = new TypeToken<Map<String, Integer>>() {
    }.getType();
    private static final Pattern CAMEL_CASE_PATTERN = Pattern.compile("([A-Z])");
    private static final int[] DT_OFFSETS = { 0, 1, -1, 2, -2 };
    private static final int[] LOGGED_DEATH_OFFSETS = { 1, 0, 2 };
    private static final int TEAMFIGHT_COOLDOWN = 15;

    // Deaths that trigger an aegis or Wraith King reincarnation are not real
    // deaths: the scoreboard does not count them. The aegis revival leaves no
    // combat log trace of its own, so the aegis case is detected from the
    // pickup chat message instead: the first death of the holder within the
    // expiry window is the reincarnation, and picking it up again opens a new
    // window. WK's ult does apply a modifier while reincarnating, at the death
    // itself. Both are collected in a pre-scan keyed by event time because the
    // chat, modifier and death entries around a reincarnation are not strictly
    // ordered in the stream. The same pass collects the deaths_log lookups:
    // gold lost on death (a separate GOLD record, also not ordered against the
    // death entry) and the dead stretches, which double as time_dead.
    private static final String WK_HERO = "npc_dota_hero_skeleton_king";
    private static final String WK_REINCARNATION_MODIFIER = "modifier_skeleton_king_reincarnation";
    private static final int AEGIS_EXPIRY_SECONDS = 300;
    // Reincarnation revives in ~3s; the shortest real respawn is far longer,
    // so a WK back on his feet this fast without a buyback reincarnated
    private static final int WK_REVIVE_MAX_SECONDS = 4;
    // EDOTA_ModifyGold_Reason: 1 = hero death (the negative bucket in gold_reasons)
    private static final int GOLD_REASON_DEATH = 1;
    // 12 = hero kill, the bounty the killer and the assisters collect. It is not
    // the mirror of reason 1: the game pays out more than the victim drops.
    private static final int GOLD_REASON_HERO_KILL = 12;

    private static final String SMOKE_MODIFIER = "modifier_smoke_of_deceit";
    // A kill still counts as made from smoke this many seconds after the
    // modifier broke: the smoke pops on proximity when the gank starts and the
    // kills land over the following fight. Calibrated against Stratz's isSmoke
    // label, whose flagged kills fall up to 29s after the break
    private static final int SMOKE_LINGER_SECONDS = 30;
    // Defensive close for windows with no remove event (smoke lasts up to 35s)
    private static final int SMOKE_MAX_SECONDS = 35;

    // Healing done to real (non-illusion) heroes, bucketed by slot and minute of
    // the event time, then emitted as a cumulative hero_healing_t series on minute
    // boundaries. Bucketed by event time in a pre-scan (rather than accumulated in
    // stream order) because combat log entries can appear in the stream after the
    // interval entry of the same game time, which would drop the final minute of
    // a match. hero_damage_t needs none of this: it samples the game's own counter.
    private Map<Integer, Map<Integer, Integer>> heroHealingMinuteBySlot = new HashMap<>();
    private Map<Integer, Integer> heroHealingCumBySlot = new HashMap<>();

    // aegis pickups: slot -> list of {pickupTime, used}
    private Map<Integer, List<int[]>> aegisPickupsBySlot = new HashMap<>();
    private Map<Integer, List<Integer>> reincarnationTimesBySlot = new HashMap<>();
    private Map<Integer, List<int[]>> deadWindowsBySlot = new HashMap<>();
    private Map<Integer, List<Integer>> buybackTimesBySlot = new HashMap<>();
    private Map<Integer, Map<Integer, Integer>> deathGoldBySlot = new HashMap<>();
    // bounty paid out, keyed by the receiving team rather than by player: the
    // gold entry names who was paid, and every payout for one death goes to the
    // side that did the killing
    private Map<Boolean, Map<Integer, Integer>> killGoldByTeam = new HashMap<>();
    // which death took the bucket for a given team and second, so a later
    // death that finds it gone can be told apart from one that paid no bounty
    private Map<String, Map<String, Object>> killGoldTakenBy = new HashMap<>();
    private String lastKillGoldKey = null;
    private boolean sharedGoldFed = false;
    private Integer wkSlot = null;

    // Smoke of Deceit windows ([add, remove] of the modifier) by slot,
    // collected in a pre-scan keyed by event time because the combat log
    // entries around a kill are not strictly ordered in the stream
    private Map<Integer, List<int[]>> smokeWindowsBySlot = new HashMap<>();

    // assists_log: the parser reports the assist and death counters on the tick
    // they move, and the game credits an assist on the same tick it counts the
    // death, so every assist lands on a tick with the deaths it can belong to.
    // One death there settles it. With two, the player can't have assisted the
    // one they killed, and anyone the combat log lists on a death other than its
    // killer did get the assist. What is still left open is marked ambiguous.
    private List<AssistRecord> assistLog = new ArrayList<>();
    private int ambiguousAssists = 0;

    // kills_log: when a tower or a creep lands the last hit on a hero, the
    // combat log has no hero as the attacker, but the game can still credit the
    // kill to a hero on the other side (the scoreboard counts it). That hero's
    // kill counter moves on the tick the death is counted, so the death's combat
    // log entry is mapped here to the slot credited with it
    private Map<Entry, Integer> creditedKiller = new IdentityHashMap<>();
    private int unpairedKills = 0;

    private static class AssistRecord {
        final Integer time;
        final Integer slot;
        final String key;
        final boolean ambiguous;

        AssistRecord(Integer time, Integer slot, String key, boolean ambiguous) {
            this.time = time;
            this.slot = slot;
            this.key = key;
            this.ambiguous = ambiguous;
        }
    }

    private static class CountedDeath {
        Integer slot;
        Integer time;
        String victim;
        Integer killerSlot;
        List<Integer> listed;
        Entry logged;
    }

    // Events in (60*(k-1), 60*k] belong to bucket k so they are included in the
    // sample taken at the minute boundary 60*k
    private int minuteBucket(Integer time) {
        return Math.max(0, (int) Math.ceil(time / 60.0));
    }

    public ParsedData createParsedDataBlob(List<Entry> entries) {
        Metadata meta = processMetadata(entries);
        ParsedData parsedData = new ParsedData();

        // Single pre-scan pass covering reincarnations, death/kill gold,
        // minute healing series, smoke windows, assists, pauses, and gold/xp adv.
        precomputeAll(entries, meta, parsedData);

        // Stream entries directly into ParsedData without materializing an
        // intermediate expanded Entry list, while tracking teamfight windows.
        List<Teamfight> teamfights = new ArrayList<>();
        Set<Entry> reincarnationDeaths = null;
        Teamfight currTeamfight = null;

        for (Entry e : entries) {
            String type = e.type;
            if (type == null) {
                continue;
            }

            switch (type) {
                case "DOTA_COMBATLOG_DAMAGE":
                    handleDamageCombat(e, parsedData, meta);
                    break;
                case "DOTA_COMBATLOG_HEAL":
                    handleHeal(e, parsedData, meta);
                    break;
                case "DOTA_COMBATLOG_DEATH": {
                    int deathOutcome = handleDeathCombat(e, parsedData, meta);
                    if (deathOutcome == DEATH_REINCARNATION) {
                        if (reincarnationDeaths == null) {
                            reincarnationDeaths = Collections.newSetFromMap(new IdentityHashMap<>());
                        }
                        reincarnationDeaths.add(e);
                    } else if (deathOutcome == DEATH_TEAMFIGHT_HERO) {
                        if (currTeamfight == null) {
                            currTeamfight = new Teamfight();
                            currTeamfight.start = e.time - TEAMFIGHT_COOLDOWN;
                            currTeamfight.end = null;
                            currTeamfight.last_death = e.time;
                            currTeamfight.deaths = 0;
                        }
                        currTeamfight.last_death = e.time;
                        currTeamfight.deaths += 1;
                    }
                    break;
                }
                case "DOTA_COMBATLOG_ABILITY":
                    handleAbility(e, parsedData, meta);
                    break;
                case "DOTA_ABILITY_LEVEL":
                    handleAbilityLevel(e, meta);
                    break;
                case "DOTA_COMBATLOG_ITEM":
                    handleItemUse(e, parsedData, meta);
                    break;
                case "DOTA_COMBATLOG_GOLD":
                    handleGold(e, parsedData, meta);
                    break;
                case "DOTA_COMBATLOG_XP":
                    handleXp(e, parsedData, meta);
                    break;
                case "DOTA_COMBATLOG_PURCHASE":
                    handlePurchase(e, parsedData, meta);
                    break;
                case "DOTA_COMBATLOG_BUYBACK":
                    handleBuyback(e, parsedData, meta);
                    break;
                case "DOTA_COMBATLOG_MULTIKILL":
                    handleMultikill(e, parsedData, meta);
                    break;
                case "DOTA_COMBATLOG_KILLSTREAK":
                    handleKillstreak(e, parsedData, meta);
                    break;
                case "pings":
                    handlePings(e, parsedData);
                    break;
                case "actions":
                    handleActions(e, parsedData);
                    break;
                case "CHAT_MESSAGE_RUNE_PICKUP":
                    handleRunePickup(e, parsedData);
                    break;
                case "CHAT_MESSAGE_RECONNECT":
                    handleConnection(e, parsedData, meta, "reconnect");
                    break;
                case "CHAT_MESSAGE_DISCONNECT_WAIT_FOR_RECONNECT":
                    handleConnection(e, parsedData, meta, "disconnect");
                    break;
                case "CHAT_MESSAGE_FIRSTBLOOD":
                    handleFirstblood(e, parsedData, meta);
                    break;
                case "CHAT_MESSAGE_AEGIS":
                case "CHAT_MESSAGE_AEGIS_STOLEN":
                case "CHAT_MESSAGE_DENIED_AEGIS":
                    handleAegisEvent(e, parsedData, meta);
                    break;
                case "CHAT_MESSAGE_ROSHAN_KILL":
                    handleRoshanKill(e, parsedData, meta);
                    break;
                case "CHAT_MESSAGE_MINIBOSS_KILL":
                    handleMinibossKill(e, parsedData, meta);
                    break;
                case "CHAT_MESSAGE_COURIER_LOST":
                    handleCourierLost(e, parsedData, meta);
                    break;
                case "chat":
                case "chatwheel":
                    parsedData.chat.add(copyForExpand(e, meta));
                    break;
                case "interval":
                    handleInterval(e, parsedData, meta);
                    if (e.time >= 0 && currTeamfight != null
                            && e.time - currTeamfight.last_death >= TEAMFIGHT_COOLDOWN) {
                        currTeamfight.end = e.time;
                        if (currTeamfight.deaths >= 3) {
                            teamfights.add(currTeamfight);
                        }
                        currTeamfight = null;
                    }
                    break;
                case "obs":
                    handleWardPlaced(e, parsedData, meta, true);
                    break;
                case "sen":
                    handleWardPlaced(e, parsedData, meta, false);
                    break;
                case "obs_left":
                    handleWardLeft(e, parsedData, meta, true);
                    break;
                case "sen_left":
                    handleWardLeft(e, parsedData, meta, false);
                    break;
                case "player_slot":
                    parsedData.players.get(Integer.valueOf(e.key)).player_slot = e.value;
                    break;
                case "cosmetics":
                    parsedData.cosmetics = GSON.fromJson(e.key, COSMETICS_MAP_TYPE);
                    break;
                case "neutral_token":
                    handleNeutralToken(e, parsedData, meta);
                    break;
                case "neutral_item_history":
                    handleNeutralItemHistoryEntry(e, parsedData, meta);
                    break;
                case "epilogue":
                default:
                    break;
            }
        }

        // Emitted after the loop because each assist is paired with its death by
        // the tick both counters moved, which the pre-scan resolves in full
        for (AssistRecord assist : assistLog) {
            PlayerData player = getPlayer(parsedData, assist.slot);
            if (player != null) {
                Map<String, Object> obj = new HashMap<>(4);
                obj.put("time", assist.time);
                obj.put("key", assist.key);
                if (assist.ambiguous) {
                    obj.put("ambiguous", Boolean.TRUE);
                }
                player.assists_log.add(obj);
            }
        }
        if (unpairedKills > 0) {
            System.err.format("kills_log: %s credited kills had no tower or creep death on their tick\n",
                    unpairedKills);
        }
        if (ambiguousAssists > 0) {
            System.err.format("assists_log: %s of %s assists shared a tick with"
                    + " more deaths than could be told apart\n",
                    ambiguousAssists, assistLog.size());
        }

        // Release precomputation state before populating teamfights
        clearPrecomputedState();

        populateTeamfights(entries, teamfights, reincarnationDeaths, meta);
        parsedData.teamfights = teamfights;

        return parsedData;
    }

    private void clearPrecomputedState() {
        heroHealingMinuteBySlot.clear();
        heroHealingCumBySlot.clear();
        aegisPickupsBySlot.clear();
        reincarnationTimesBySlot.clear();
        deadWindowsBySlot.clear();
        buybackTimesBySlot.clear();
        deathGoldBySlot.clear();
        killGoldByTeam.clear();
        killGoldTakenBy.clear();
        smokeWindowsBySlot.clear();
        assistLog.clear();
        creditedKiller.clear();
    }

    private void precomputeAll(List<Entry> entries, Metadata meta, ParsedData parsedData) {
        wkSlot = meta.hero_to_slot.get(WK_HERO);
        Map<Integer, Integer> lastState = new HashMap<>(16);
        Map<Integer, Integer> deadSince = new HashMap<>(16);
        Map<Integer, Integer> smokeOpenSince = new HashMap<>(16);

        Map<Integer, List<Entry>> heroDeathsByTick = new HashMap<>();
        Map<Integer, List<Integer>> deathTicks = new HashMap<>();
        List<Entry> assistTicks = new ArrayList<>();
        List<Entry> killTicks = new ArrayList<>();

        Map<Integer, Integer> goldAdvTime = new HashMap<>();
        Map<Integer, Integer> xpAdvTime = new HashMap<>();

        for (Entry e : entries) {
            String type = e.type;
            if (type == null) {
                continue;
            }
            switch (type) {
                case "interval": {
                    if (e.time != null) {
                        if (e.slot != null && e.life_state != null) {
                            Integer prev = lastState.get(e.slot);
                            if ((prev == null || prev == 0) && e.life_state != 0) {
                                deadSince.put(e.slot, e.time);
                            } else if (prev != null && prev != 0 && e.life_state == 0) {
                                Integer start = deadSince.remove(e.slot);
                                if (start != null) {
                                    deadWindowsBySlot.computeIfAbsent(e.slot, k -> new ArrayList<>())
                                            .add(new int[] { start, e.time });
                                }
                            }
                            lastState.put(e.slot, e.life_state);
                        }
                        if (e.time >= 0 && e.time % 60 == 0) {
                            Integer playerSlot = meta.slot_to_player_slot.get(e.slot);
                            if (playerSlot != null) {
                                int g = isRadiant(playerSlot) ? e.gold : -e.gold;
                                int x = isRadiant(playerSlot) ? e.xp : -e.xp;
                                goldAdvTime.merge(e.time, g, Integer::sum);
                                xpAdvTime.merge(e.time, x, Integer::sum);
                            }
                        }
                    }
                    break;
                }
                case "DOTA_COMBATLOG_HEAL": {
                    if (e.time != null && e.value != null
                            && e.targethero != null && e.targethero
                            && (e.targetillusion == null || !e.targetillusion)
                            && e.targetname != null && !e.targetname.equals(e.sourcename)) {
                        Integer sourceSlot = meta.hero_to_slot.get(e.sourcename);
                        if (sourceSlot != null) {
                            heroHealingMinuteBySlot.computeIfAbsent(sourceSlot, k -> new HashMap<>())
                                    .merge(minuteBucket(e.time), e.value, Integer::sum);
                        }
                    }
                    break;
                }
                case "DOTA_COMBATLOG_GOLD": {
                    if (e.time != null && e.gold_reason != null && e.targetname != null && e.value != null) {
                        Integer slot = meta.hero_to_slot.get(e.targetname);
                        Integer playerSlot = slot == null ? null : meta.slot_to_player_slot.get(slot);
                        if (slot != null && e.gold_reason == GOLD_REASON_DEATH) {
                            deathGoldBySlot.computeIfAbsent(slot, k -> new HashMap<>())
                                    .merge(e.time, Math.abs(e.value), Integer::sum);
                        } else if (playerSlot != null && e.gold_reason == GOLD_REASON_HERO_KILL) {
                            killGoldByTeam.computeIfAbsent(isRadiant(playerSlot), k -> new HashMap<>())
                                    .merge(e.time, e.value, Integer::sum);
                        }
                    }
                    break;
                }
                case "DOTA_COMBATLOG_MODIFIER_ADD": {
                    if (e.time != null && e.targetname != null) {
                        if (WK_REINCARNATION_MODIFIER.equals(e.inflictor)) {
                            Integer slot = meta.hero_to_slot.get(e.targetname);
                            if (slot != null) {
                                reincarnationTimesBySlot.computeIfAbsent(slot, k -> new ArrayList<>()).add(e.time);
                            }
                        } else if (SMOKE_MODIFIER.equals(e.inflictor)) {
                            Integer slot = meta.hero_to_slot.get(e.targetname);
                            if (slot != null) {
                                smokeOpenSince.putIfAbsent(slot, e.time);
                            }
                        }
                    }
                    break;
                }
                case "DOTA_COMBATLOG_MODIFIER_REMOVE": {
                    if (e.time != null && e.targetname != null && SMOKE_MODIFIER.equals(e.inflictor)) {
                        Integer slot = meta.hero_to_slot.get(e.targetname);
                        if (slot != null) {
                            Integer start = smokeOpenSince.remove(slot);
                            if (start != null) {
                                smokeWindowsBySlot.computeIfAbsent(slot, k -> new ArrayList<>())
                                        .add(new int[] { start, e.time });
                            }
                        }
                    }
                    break;
                }
                case "DOTA_COMBATLOG_BUYBACK": {
                    if (e.time != null && e.value != null) {
                        buybackTimesBySlot.computeIfAbsent(e.value, k -> new ArrayList<>()).add(e.time);
                    }
                    break;
                }
                case "CHAT_MESSAGE_AEGIS":
                case "CHAT_MESSAGE_AEGIS_STOLEN": {
                    if (e.time != null && e.player1 != null) {
                        aegisPickupsBySlot.computeIfAbsent(e.player1, k -> new ArrayList<>())
                                .add(new int[] { e.time, 0 });
                    }
                    break;
                }
                case "DOTA_COMBATLOG_DEATH": {
                    if (e.tick != null && (e.targetillusion == null || !e.targetillusion)) {
                        heroDeathsByTick.computeIfAbsent(e.tick, k -> new ArrayList<>(2)).add(e);
                    }
                    break;
                }
                case "assist_tick":
                    assistTicks.add(e);
                    break;
                case "kill_tick":
                    killTicks.add(e);
                    break;
                case "death_tick":
                    deathTicks.computeIfAbsent(e.tick, k -> new ArrayList<>(2)).add(e.slot);
                    break;
                case "game_paused": {
                    if ("pause_duration".equals(e.key) && e.value != null && e.value > 0) {
                        Pause pause = new Pause();
                        pause.time = e.time;
                        pause.duration = e.value;
                        parsedData.pauses.add(pause);
                    }
                    break;
                }
                default:
                    break;
            }
        }

        for (Map.Entry<Integer, Integer> open : smokeOpenSince.entrySet()) {
            smokeWindowsBySlot.computeIfAbsent(open.getKey(), k -> new ArrayList<>())
                    .add(new int[] { open.getValue(), open.getValue() + SMOKE_MAX_SECONDS });
        }

        List<Integer> sortedKeys = new ArrayList<>(goldAdvTime.keySet());
        Collections.sort(sortedKeys);
        for (Integer key : sortedKeys) {
            parsedData.radiant_gold_adv.add(goldAdvTime.get(key));
            parsedData.radiant_xp_adv.add(xpAdvTime.get(key));
        }

        resolveAssistsAndCreditedKills(heroDeathsByTick, deathTicks, assistTicks, killTicks, meta);
    }

    private void resolveAssistsAndCreditedKills(
            Map<Integer, List<Entry>> heroDeathsByTick,
            Map<Integer, List<Integer>> deathTicks,
            List<Entry> assistTicks,
            List<Entry> killTicks,
            Metadata meta) {
        Map<Integer, List<CountedDeath>> countedByTick = new HashMap<>(deathTicks.size() * 2);
        for (Map.Entry<Integer, List<Integer>> tick : deathTicks.entrySet()) {
            for (Integer slot : tick.getValue()) {
                CountedDeath death = new CountedDeath();
                death.slot = slot;
                Entry logged = loggedDeath(heroDeathsByTick, tick.getKey(), slot, meta);
                if (logged != null) {
                    death.victim = logged.targetname;
                    death.time = logged.time;
                    death.killerSlot = meta.hero_to_slot.get(logged.sourcename);
                    death.listed = logged.assist_slots;
                    death.logged = logged;
                } else {
                    // no combat log entry to take the name from: any name the
                    // match maps to that slot
                    for (Map.Entry<String, Integer> hero : meta.hero_to_slot.entrySet()) {
                        if (slot.equals(hero.getValue())) {
                            death.victim = hero.getKey();
                            break;
                        }
                    }
                }
                countedByTick.computeIfAbsent(tick.getKey(), k -> new ArrayList<>(2)).add(death);
            }
        }
        creditKillsWithoutHeroAttacker(killTicks, countedByTick, meta);
        for (Entry increment : assistTicks) {
            List<CountedDeath> deaths = countedByTick.get(increment.tick);
            Integer playerSlot = meta.slot_to_player_slot.get(increment.slot);
            if (deaths == null || playerSlot == null) {
                continue;
            }
            int n = increment.value;
            List<CountedDeath> enemies = new ArrayList<>(deaths.size());
            for (CountedDeath death : deaths) {
                Integer victimSlot = meta.slot_to_player_slot.get(death.slot);
                if (victimSlot != null && isRadiant(victimSlot) != isRadiant(playerSlot)) {
                    enemies.add(death);
                }
            }
            // the game also credits some assists on a death on the player's own
            // side, on the same tick; those count on the scoreboard too
            List<CountedDeath> candidates = enemies.isEmpty() ? deaths : enemies;
            if (candidates.size() > n) {
                List<CountedDeath> notKilled = new ArrayList<>(candidates.size());
                for (CountedDeath death : candidates) {
                    if (!increment.slot.equals(death.killerSlot)) {
                        notKilled.add(death);
                    }
                }
                if (notKilled.size() >= n) {
                    candidates = notKilled;
                }
            }
            if (candidates.size() > n) {
                List<CountedDeath> listed = new ArrayList<>(candidates.size());
                for (CountedDeath death : candidates) {
                    if (death.listed != null && death.listed.contains(increment.slot)) {
                        listed.add(death);
                    }
                }
                if (listed.size() >= n) {
                    candidates = listed;
                }
            }
            boolean tied = candidates.size() > n;
            if (tied) {
                ambiguousAssists += n;
            }
            for (int i = 0; i < n; i++) {
                CountedDeath death = candidates.get(Math.min(i, candidates.size() - 1));
                assistLog.add(new AssistRecord(
                        death.time != null ? death.time : increment.time,
                        increment.slot,
                        death.victim,
                        tied));
            }
        }
    }

    private void creditKillsWithoutHeroAttacker(List<Entry> killTicks,
            Map<Integer, List<CountedDeath>> countedByTick, Metadata meta) {
        Map<Integer, Map<Integer, Integer>> byTick = new HashMap<>();
        for (Entry k : killTicks) {
            byTick.computeIfAbsent(k.tick, t -> new HashMap<>(4)).merge(k.slot, k.value, Integer::sum);
        }
        for (Map.Entry<Integer, Map<Integer, Integer>> tick : byTick.entrySet()) {
            List<CountedDeath> deaths = countedByTick.get(tick.getKey());
            if (deaths == null) {
                continue;
            }
            Map<Integer, Integer> left = new HashMap<>(tick.getValue());
            // the kills the combat log already gives to the hero that moved
            for (CountedDeath death : deaths) {
                if (death.killerSlot != null && left.getOrDefault(death.killerSlot, 0) > 0) {
                    left.merge(death.killerSlot, -1, Integer::sum);
                }
            }
            for (Map.Entry<Integer, Integer> credit : left.entrySet()) {
                Integer killer = credit.getKey();
                Integer killerPlayerSlot = meta.slot_to_player_slot.get(killer);
                for (int i = 0; i < credit.getValue(); i++) {
                    CountedDeath pick = null;
                    for (CountedDeath death : deaths) {
                        Integer victimPlayerSlot = meta.slot_to_player_slot.get(death.slot);
                        if (death.killerSlot == null && death.logged != null
                                && !creditedKiller.containsKey(death.logged)
                                && killerPlayerSlot != null && victimPlayerSlot != null
                                && isRadiant(victimPlayerSlot) != isRadiant(killerPlayerSlot)) {
                            pick = death;
                            break;
                        }
                    }
                    if (pick == null) {
                        unpairedKills += 1;
                        continue;
                    }
                    creditedKiller.put(pick.logged, killer);
                }
            }
        }
    }

    // the combat log entry for a counted death, one tick before the counter moves.
    // A Meepo death is logged once per Meepo, with the clones dying to Meepo
    // himself, so the entry with another attacker is the one that counts
    private Entry loggedDeath(Map<Integer, List<Entry>> heroDeathsByTick, Integer tick, Integer slot,
            Metadata meta) {
        for (int offset : LOGGED_DEATH_OFFSETS) {
            List<Entry> logged = heroDeathsByTick.get(tick - offset);
            if (logged == null) {
                continue;
            }
            Entry match = null;
            for (Entry e : logged) {
                if (slot.equals(meta.hero_to_slot.get(e.targetname))) {
                    if (match == null || (e.targetname.equals(match.sourcename)
                            && !e.targetname.equals(e.sourcename))) {
                        match = e;
                    }
                }
            }
            if (match != null) {
                return match;
            }
        }
        return null;
    }

    private boolean consumeReincarnationDeath(Integer slot, Integer time) {
        if (slot == null || time == null) {
            return false;
        }
        // WK's base reincarnation modifier, when logged
        List<Integer> wk = reincarnationTimesBySlot.get(slot);
        if (wk != null) {
            for (Integer r : wk) {
                if (Math.abs(r - time) <= 3) {
                    return true;
                }
            }
        }
        // WK back on his feet within seconds and without a buyback: the
        // scepter/facet variants of Reincarnation leave no modifier entry, but
        // the revive shows in the life_state intervals
        if (slot.equals(wkSlot)) {
            List<int[]> windows = deadWindowsBySlot.get(slot);
            if (windows != null) {
                for (int[] w : windows) {
                    if (w[0] >= time - 1 && w[0] <= time + 3
                            && w[1] - w[0] <= WK_REVIVE_MAX_SECONDS
                            && !hasBuybackBetween(slot, w[0], w[1])) {
                        return true;
                    }
                }
            }
        }
        // first death while holding a non-expired aegis is the aegis
        // reincarnation; the pickup is consumed so later deaths count
        List<int[]> pickups = aegisPickupsBySlot.get(slot);
        if (pickups != null) {
            for (int[] p : pickups) {
                if (p[1] == 0 && time >= p[0] && time <= p[0] + AEGIS_EXPIRY_SECONDS) {
                    p[1] = 1;
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasBuybackBetween(Integer slot, int from, int to) {
        List<Integer> times = buybackTimesBySlot.get(slot);
        if (times == null) {
            return false;
        }
        for (Integer t : times) {
            if (t >= from && t <= to) {
                return true;
            }
        }
        return false;
    }

    private boolean wasSmoked(Integer slot, Integer time) {
        List<int[]> windows = slot == null ? null : smokeWindowsBySlot.get(slot);
        if (windows == null || time == null) {
            return false;
        }
        for (int[] w : windows) {
            if (time >= w[0] && time <= w[1] + SMOKE_LINGER_SECONDS) {
                return true;
            }
        }
        return false;
    }

    private Integer lookupDeathGold(Integer slot, Integer time) {
        Map<Integer, Integer> byTime = slot == null ? null : deathGoldBySlot.get(slot);
        if (byTime == null || time == null) {
            return 0;
        }
        for (int dt : DT_OFFSETS) {
            Integer v = byTime.remove(time + dt);
            if (v != null) {
                return v;
            }
        }
        return 0;
    }

    // Same shape as lookupDeathGold, and the same limitation: the bucket for a
    // second is consumed by the first death that claims it, so two deaths on the
    // same side within the same second split as everything/nothing. Their sum is
    // still the gold that side fed.
    private Integer lookupKillGold(Boolean receivingTeamIsRadiant, Integer time) {
        Map<Integer, Integer> byTime = receivingTeamIsRadiant == null
                ? null
                : killGoldByTeam.get(receivingTeamIsRadiant);
        if (byTime == null || time == null) {
            return 0;
        }
        for (int dt : DT_OFFSETS) {
            Integer v = byTime.remove(time + dt);
            if (v != null) {
                lastKillGoldKey = receivingTeamIsRadiant + ":" + (time + dt);
                return v;
            }
        }
        for (int dt : DT_OFFSETS) {
            Map<String, Object> other = killGoldTakenBy.get(receivingTeamIsRadiant + ":" + (time + dt));
            if (other != null) {
                // another death on this side already took the bucket: that one
                // reads the whole payout and this one reads 0, so neither number
                // stands on its own. Their sum still does, and both say so
                other.put("gold_fed_shared", Boolean.TRUE);
                sharedGoldFed = true;
                break;
            }
        }
        return 0;
    }

    private Integer lookupTimeDead(Integer slot, Integer time) {
        List<int[]> windows = slot == null ? null : deadWindowsBySlot.get(slot);
        if (windows == null || time == null) {
            return null;
        }
        for (int[] w : windows) {
            // the life_state flip shows up on the tick after the death event
            if (w[0] >= time - 1 && w[0] <= time + 3) {
                return w[1] - w[0];
            }
        }
        return null;
    }

    private void greevilsGreed(Entry e, ParsedData container, Metadata meta) {
        if (e.greevils_greed_stack != null) {
            Integer alchSlot = meta.hero_to_slot.get("npc_dota_hero_alchemist");
            if (alchSlot != null) {
                PlayerData alchPlayer = container.players.get(alchSlot);
                int goldBase = 3;
                int goldStack = Math.min(e.greevils_greed_stack * 3, 18);

                if (alchPlayer.performance_others == null) {
                    alchPlayer.performance_others = new HashMap<>(4);
                }
                alchPlayer.performance_others.merge("greevils_greed_gold", goldBase + goldStack, Integer::sum);
            }
        }
    }

    private void handleDamageCombat(Entry e, ParsedData container, Metadata meta) {
        String unit = e.sourcename;
        String key = computeIllusionString(e.targetname, e.targetillusion);
        String inflictor = translate(e.inflictor);
        int val = e.value != null ? e.value : 1;

        Integer damageSlot = e.slot != null ? e.slot : meta.hero_to_slot.get(unit);
        PlayerData damagePlayer = getPlayer(container, damageSlot);
        if (damagePlayer != null) {
            damagePlayer.damage.merge(key, val, Integer::sum);
        }

        if (e.targethero != null && e.targethero &&
                (e.targetillusion == null || !e.targetillusion)) {

            Integer targetSlot = meta.hero_to_slot.get(key);
            PlayerData targetPlayer = getPlayer(container, targetSlot);
            if (targetPlayer != null) {
                targetPlayer.damage_taken.merge(unit, val, Integer::sum);
            }

            Integer unitSlot = meta.hero_to_slot.get(unit);
            PlayerData unitPlayer = getPlayer(container, unitSlot);
            if (unitPlayer != null) {
                addNestedMapInt(unitPlayer.damage_targets,
                        String.valueOf(inflictor),
                        String.valueOf(translate(e.targetname)),
                        e.value);
                unitPlayer.hero_hits.merge(inflictor, 1, Integer::sum);
            }

            if (!key.equals(unit)) {
                if (unitPlayer != null) {
                    unitPlayer.damage_inflictor.merge(inflictor, val, Integer::sum);

                    if (unitPlayer.max_hero_hit.value == null || e.value > unitPlayer.max_hero_hit.value) {
                        Entry maxHeroHit = new Entry();
                        maxHeroHit.type = "max_hero_hit";
                        maxHeroHit.time = e.time;
                        maxHeroHit.max = true;
                        maxHeroHit.inflictor = inflictor;
                        maxHeroHit.unit = unit;
                        maxHeroHit.key = key;
                        maxHeroHit.value = e.value;
                        maxHeroHit.slot = unitSlot;
                        maxHeroHit.player_slot = meta.slot_to_player_slot.get(unitSlot);
                        unitPlayer.max_hero_hit = maxHeroHit;
                    }
                }

                if (e.sourcename != null && e.sourcename.contains("npc_dota_hero_") && targetPlayer != null) {
                    targetPlayer.damage_inflictor_received.merge(inflictor, val, Integer::sum);
                }
            }
        }
    }

    private void handleHeal(Entry e, ParsedData container, Metadata meta) {
        Integer slot = e.slot != null ? e.slot : meta.hero_to_slot.get(e.sourcename);
        PlayerData player = getPlayer(container, slot);
        if (player != null) {
            String key = computeIllusionString(e.targetname, e.targetillusion);
            player.healing.merge(key, e.value != null ? e.value : 1, Integer::sum);
        }
    }

    private static final int DEATH_NORMAL = 0;
    private static final int DEATH_REINCARNATION = 1;
    private static final int DEATH_TEAMFIGHT_HERO = 2;

    private int handleDeathCombat(Entry e, ParsedData container, Metadata meta) {
        String unit = e.sourcename;
        String key = computeIllusionString(e.targetname, e.targetillusion);

        if (e.targetname != null && (e.targetname.contains("_tower") ||
                e.targetname.contains("_rax_") || e.targetname.contains("_healers") ||
                e.targetname.contains("_fort"))) {
            Entry buildingKill = new Entry();
            buildingKill.time = e.time;
            buildingKill.type = "building_kill";
            buildingKill.unit = unit;
            buildingKill.key = key;
            Integer slot = meta.hero_to_slot.get(unit);
            buildingKill.slot = slot;
            buildingKill.player_slot = slot != null ? meta.slot_to_player_slot.get(slot) : null;
            container.objectives.add(buildingKill);
        }

        Integer victimSlot = meta.hero_to_slot.get(key);
        if (consumeReincarnationDeath(victimSlot, e.time)) {
            return DEATH_REINCARNATION;
        }

        boolean suicide = e.attackername != null && e.attackername.equals(key)
                && (e.attackerillusion == null || !e.attackerillusion);

        if (e.targethero != null && e.targethero &&
                (e.targetillusion == null || !e.targetillusion)) {
            // deaths_log includes self-kills (e.g. Techies suicide): the death is
            // real (it counts on the scoreboard and loses gold) even though no
            // kill is credited below
            Integer victimPlayerSlot = victimSlot == null ? null : meta.slot_to_player_slot.get(victimSlot);
            Integer goldLost = lookupDeathGold(victimSlot, e.time);
            lastKillGoldKey = null;
            sharedGoldFed = false;
            // a suicide pays the other side nothing, so it must not take the
            // bucket for its second: another death there earned it
            Integer goldFed = suicide ? 0 : lookupKillGold(
                    victimPlayerSlot == null ? null : !isRadiant(victimPlayerSlot), e.time);
            Integer timeDead = lookupTimeDead(victimSlot, e.time);

            Map<String, Object> obj = new HashMap<>(8);
            obj.put("time", e.time);
            obj.put("key", unit);
            obj.put("gold_lost", goldLost);
            obj.put("gold_fed", goldFed);
            if (sharedGoldFed) {
                obj.put("gold_fed_shared", Boolean.TRUE);
            }
            if (timeDead != null) {
                obj.put("time_dead", timeDead);
            }

            PlayerData victimPlayer = getPlayer(container, victimSlot);
            if (victimPlayer != null) {
                victimPlayer.deaths_log.add(obj);
            }
            if (lastKillGoldKey != null) {
                killGoldTakenBy.put(lastKillGoldKey, obj);
            }
        }

        // Suicides (e.g. Techies) are not kills, but only when the attacker is
        // the victim itself: an illusion OF the victim landing the killing blow
        // (Dark Portrait, Disruption, Wall of Replica) has the same unit name
        // while the kill belongs to the illusion's owner, which sourcename
        // already resolves to
        if (suicide) {
            return DEATH_NORMAL;
        }

        // the combat log flags the Spirit Bear as a hero too, but killing it
        // isn't a hero kill on the scoreboard
        if (e.targethero != null && e.targethero &&
                (e.targetillusion == null || !e.targetillusion)
                && key != null && key.startsWith("npc_dota_hero_")) {

            Integer killerSlot = meta.hero_to_slot.get(unit);
            if (killerSlot == null && creditedKiller.containsKey(e)) {
                // a tower or creep kill the game credited to a hero
                killerSlot = creditedKiller.get(e);
            }
            PlayerData killerPlayer = getPlayer(container, killerSlot);
            if (killerPlayer != null) {
                Map<String, Object> killObj = new HashMap<>(8);
                killObj.put("time", e.time);
                killObj.put("key", key);
                if (e.tracked_death != null) {
                    killObj.put("tracked_death", e.tracked_death);
                    killObj.put("tracked_sourcename", e.tracked_sourcename);
                }
                if (wasSmoked(killerSlot, e.time)) {
                    killObj.put("smoke", Boolean.TRUE);
                }
                killerPlayer.kills_log.add(killObj);
            }

            PlayerData victimPlayer = getPlayer(container, victimSlot);
            if (victimPlayer != null) {
                victimPlayer.killed_by.merge(unit, 1, Integer::sum);
            }
        }

        Integer killedSlot = e.slot != null ? e.slot : meta.hero_to_slot.get(unit);
        PlayerData killedPlayer = getPlayer(container, killedSlot);
        if (killedPlayer != null) {
            killedPlayer.killed.merge(key, 1, Integer::sum);
            greevilsGreed(e, container, meta);
        }

        if (e.targethero != null && e.targethero && e.targetillusion != null && !e.targetillusion) {
            return DEATH_TEAMFIGHT_HERO;
        }
        return DEATH_NORMAL;
    }

    private void handleAbility(Entry e, ParsedData container, Metadata meta) {
        Integer slot = meta.hero_to_slot.get(e.attackername);
        PlayerData player = getPlayer(container, slot);
        if (player == null) {
            return;
        }
        String inflictor = translate(e.inflictor);
        player.ability_uses.merge(inflictor, 1, Integer::sum);

        if (e.targethero != null && e.targethero &&
                (e.targetillusion == null || !e.targetillusion)) {
            addNestedMapInt(player.ability_targets,
                    String.valueOf(inflictor),
                    String.valueOf(translate(e.targetname)),
                    1);
        }
    }

    private void handleAbilityLevel(Entry e, Metadata meta) {
        meta.ability_levels.computeIfAbsent(e.targetname, k -> new HashMap<>())
                .put(translate(e.valuename), e.abilitylevel);
    }

    private void handleItemUse(Entry e, ParsedData container, Metadata meta) {
        Integer slot = meta.hero_to_slot.get(e.attackername);
        PlayerData player = getPlayer(container, slot);
        if (player != null) {
            player.item_uses.merge(translate(e.inflictor), 1, Integer::sum);
        }
    }

    private void handleGold(Entry e, ParsedData container, Metadata meta) {
        Integer slot = meta.hero_to_slot.get(e.targetname);
        PlayerData player = getPlayer(container, slot);
        if (player != null) {
            player.gold_reasons.merge(String.valueOf(e.gold_reason), e.value != null ? e.value : 1, Integer::sum);
        }
    }

    private void handleXp(Entry e, ParsedData container, Metadata meta) {
        Integer slot = meta.hero_to_slot.get(e.targetname);
        PlayerData player = getPlayer(container, slot);
        if (player != null) {
            player.xp_reasons.merge(String.valueOf(e.xp_reason), e.value != null ? e.value : 1, Integer::sum);
        }
    }

    private void handlePurchase(Entry e, ParsedData container, Metadata meta) {
        Integer slot = meta.hero_to_slot.get(e.targetname);
        PlayerData player = getPlayer(container, slot);
        if (player == null) {
            return;
        }
        String key = translate(e.valuename);
        player.purchase.merge(key, 1, Integer::sum);

        if (key != null && !key.startsWith("recipe_")) {
            Map<String, Object> obj = new HashMap<>(4);
            obj.put("time", e.time);
            obj.put("key", key);
            int maxCharges = "tango".equals(key) ? 3 : 1;
            if (e.charges != null && e.charges > maxCharges) {
                obj.put("charges", e.charges);
            }
            player.purchase_log.add(obj);
        }
    }

    private void handleBuyback(Entry e, ParsedData container, Metadata meta) {
        PlayerData player = getPlayer(container, e.value);
        if (player != null) {
            Entry buyback = new Entry();
            buyback.time = e.time;
            buyback.slot = e.value;
            buyback.player_slot = meta.slot_to_player_slot.get(e.value);
            buyback.type = "buyback_log";
            player.buyback_log.add(buyback);
        }
    }

    private void handleMultikill(Entry e, ParsedData container, Metadata meta) {
        Integer slot = meta.hero_to_slot.get(e.attackername);
        PlayerData player = getPlayer(container, slot);
        if (player != null) {
            player.multi_kills.merge(String.valueOf(e.value), 1, Integer::sum);
        }
    }

    private void handleKillstreak(Entry e, ParsedData container, Metadata meta) {
        Integer slot = meta.hero_to_slot.get(e.attackername);
        PlayerData player = getPlayer(container, slot);
        if (player != null) {
            player.kill_streaks.merge(String.valueOf(e.value), 1, Integer::sum);
        }
    }

    private void handlePings(Entry e, ParsedData container) {
        PlayerData player = getPlayer(container, e.slot);
        if (player != null) {
            player.pings.merge("0", 1, Integer::sum);
        }
    }

    private void handleActions(Entry e, ParsedData container) {
        PlayerData player = getPlayer(container, e.slot);
        if (player != null) {
            player.actions.merge(e.key, 1, Integer::sum);
        }
    }

    private void handleRunePickup(Entry e, ParsedData container) {
        PlayerData player = getPlayer(container, e.player1);
        if (player != null) {
            String key = String.valueOf(e.value);
            player.runes.merge(key, 1, Integer::sum);
            Map<String, Object> obj = new HashMap<>(4);
            obj.put("time", e.time);
            obj.put("key", key);
            player.runes_log.add(obj);
        }
    }

    private void handleConnection(Entry e, ParsedData container, Metadata meta, String event) {
        PlayerData player = getPlayer(container, e.player1);
        if (player != null) {
            Entry conn = new Entry();
            conn.time = e.time;
            conn.type = "connection_log";
            conn.slot = e.player1;
            conn.player_slot = meta.slot_to_player_slot.get(e.player1);
            conn.event = event;
            player.connection_log.add(conn);
        }
    }

    private void handleFirstblood(Entry e, ParsedData container, Metadata meta) {
        Entry firstblood = new Entry();
        firstblood.time = e.time;
        firstblood.type = e.type;
        firstblood.slot = e.player1;
        firstblood.player_slot = e.player1 != null ? meta.slot_to_player_slot.get(e.player1) : null;
        firstblood.key = String.valueOf(e.player2);
        container.objectives.add(firstblood);
    }

    private void handleAegisEvent(Entry e, ParsedData container, Metadata meta) {
        Entry aegis = new Entry();
        aegis.time = e.time;
        aegis.type = e.type;
        aegis.slot = e.player1;
        aegis.player_slot = e.player1 != null ? meta.slot_to_player_slot.get(e.player1) : null;
        container.objectives.add(aegis);
    }

    private void handleRoshanKill(Entry e, ParsedData container, Metadata meta) {
        Entry roshanKill = new Entry();
        roshanKill.time = e.time;
        roshanKill.type = e.type;
        roshanKill.team = e.player1;
        container.objectives.add(roshanKill);
    }

    private void handleMinibossKill(Entry e, ParsedData container, Metadata meta) {
        Entry minibossKill = new Entry();
        minibossKill.time = e.time;
        minibossKill.type = e.type;
        minibossKill.slot = e.player1;
        minibossKill.player_slot = e.player1 != null ? meta.slot_to_player_slot.get(e.player1) : null;
        minibossKill.team = e.value;
        container.objectives.add(minibossKill);
    }

    private void handleCourierLost(Entry e, ParsedData container, Metadata meta) {
        Integer team;
        Integer killer;

        if (e.player2 == null) {
            team = e.player1;
            killer = null;
        } else {
            team = e.player2;
            if (e.player1 != null && e.player1 > -1) {
                killer = meta.slot_to_player_slot.get(e.player1);
            } else if (e.player1 != null && e.player1 == -1) {
                killer = -1;
            } else {
                killer = null;
            }
        }

        Entry courierLost = new Entry();
        courierLost.time = e.time;
        courierLost.type = e.type;
        courierLost.value = e.value;
        courierLost.killer = killer;
        courierLost.team = team;
        container.objectives.add(courierLost);
    }

    private void handleWardPlaced(Entry e, ParsedData container, Metadata meta, boolean isObs) {
        Integer slot = e.slot != null ? e.slot : meta.hero_to_slot.get(e.unit);
        PlayerData player = getPlayer(container, slot);
        if (player == null) {
            return;
        }

        if (e.x != null && e.y != null) {
            Map<String, HashMap<String, Integer>> posMap = isObs ? player.obs : player.sen;
            if (e.key != null) {
                int[] coords = GSON.fromJson(e.key, int[].class);
                addPosData(posMap, coords[0], coords[1]);
            } else {
                addPosData(posMap, Math.round(roundCoord(e.x)), Math.round(roundCoord(e.y)));
            }
        }

        Entry logEntry = copyForExpand(e, meta);
        logEntry.type = isObs ? "obs_log" : "sen_log";
        if (isObs) {
            player.obs_log.add(logEntry);
        } else {
            player.sen_log.add(logEntry);
        }
    }

    private void handleWardLeft(Entry e, ParsedData container, Metadata meta, boolean isObs) {
        Integer slot = e.slot != null ? e.slot : meta.hero_to_slot.get(e.unit);
        PlayerData player = getPlayer(container, slot);
        if (player == null) {
            return;
        }
        Entry logEntry = copyForExpand(e, meta);
        logEntry.type = isObs ? "obs_left_log" : "sen_left_log";
        if (isObs) {
            player.obs_left_log.add(logEntry);
        } else {
            player.sen_left_log.add(logEntry);
        }
    }

    private void handleNeutralToken(Entry e, ParsedData container, Metadata meta) {
        Integer slot = e.slot != null ? e.slot : meta.hero_to_slot.get(e.unit);
        PlayerData player = getPlayer(container, slot);
        if (player != null) {
            Map<String, Object> obj = new HashMap<>(4);
            obj.put("time", e.time);
            obj.put("key", e.key);
            player.neutral_tokens_log.add(obj);
        }
    }

    private void handleNeutralItemHistoryEntry(Entry e, ParsedData container, Metadata meta) {
        Integer slot = e.slot != null ? e.slot : meta.hero_to_slot.get(e.unit);
        PlayerData player = getPlayer(container, slot);
        if (player == null) {
            return;
        }

        String itemName = CAMEL_CASE_PATTERN.matcher(e.key).replaceAll("_$1").toLowerCase().replace("__", "_");
        if (itemName.startsWith("_")) {
            itemName = itemName.substring(1);
        }
        if ("enhancement_timelss".equals(itemName)) {
            itemName = "enhancement_timeless";
        }

        Map<String, Object> existing = null;
        for (Map<String, Object> obj : player.neutral_item_history) {
            if (e.time.equals(obj.get("time"))) {
                existing = obj;
                break;
            }
        }

        if (existing == null) {
            existing = new HashMap<>(4);
            existing.put("time", e.time);
            player.neutral_item_history.add(existing);
        }

        if (e.isNeutralActiveDrop != null && e.isNeutralActiveDrop) {
            existing.put("item_neutral", itemName);
        }
        if (e.isNeutralPassiveDrop != null && e.isNeutralPassiveDrop) {
            existing.put("item_neutral_enhancement", itemName);
        }
    }

    private void handleInterval(Entry e, ParsedData container, Metadata meta) {
        if (e.time >= 0) {
            PlayerData player = getPlayer(container, e.slot);
            if (player != null) {
                player.stuns = e.stuns;
                player.life_state.merge(String.valueOf(e.life_state), 1, Integer::sum);
                player.obs_placed = e.obs_placed;
                player.sen_placed = e.sen_placed;
                player.creeps_stacked = e.creeps_stacked;
                player.camps_stacked = e.camps_stacked;
                player.rune_pickups = e.rune_pickups;
                player.randomed = e.randomed;
                player.repicked = e.repicked;
                player.pred_vict = e.pred_vict;
                player.firstblood_claimed = e.firstblood_claimed;
                player.teamfight_participation = e.teamfight_participation;
                player.towers_killed = e.towers_killed;
                player.roshans_killed = e.roshans_killed;
                player.observers_placed = e.observers_placed;
            }

            if (e.time % 60 == 0) {
                int minuteIdx = e.time / 60;
                int healCum = heroHealingCumBySlot.getOrDefault(e.slot, 0)
                        + heroHealingMinuteBySlot.getOrDefault(e.slot, Collections.emptyMap())
                                .getOrDefault(minuteIdx, 0);
                heroHealingCumBySlot.put(e.slot, healCum);

                if (player != null) {
                    player.times.add(e.time);
                    player.gold_t.add(e.gold);
                    player.xp_t.add(e.xp);
                    player.lh_t.add(e.lh);
                    player.dn_t.add(e.denies);
                    if (e.networth != null) {
                        // not present in old replays; leave the array empty rather than filling with nulls
                        player.networth_t.add(e.networth);
                    }
                    if (e.camps_stacked != null) {
                        // not present in old replays; leave the array empty rather than filling with nulls
                        player.camps_stacked_t.add(e.camps_stacked);
                    }
                    if (e.tower_damage != null) {
                        // not present in old replays; leave the array empty rather than filling with nulls
                        player.tower_damage_t.add(e.tower_damage);
                    }
                    if (e.hero_damage != null) {
                        // the game's own hero damage counter; not present in old replays,
                        // which leave the array empty rather than filling with nulls
                        player.hero_damage_t.add(e.hero_damage);
                    }
                    player.hero_healing_t.add(healCum);
                }
            }
        }

        if (e.time <= 600 && e.x != null && e.y != null) {
            PlayerData player = getPlayer(container, e.slot);
            if (player != null) {
                float rx = e.time >= 0 ? roundCoord(e.x) : e.x;
                float ry = e.time >= 0 ? roundCoord(e.y) : e.y;
                addPosData(player.lane_pos, Math.round(rx), Math.round(ry));
            }
        }
    }

    private void populateTeamfights(List<Entry> entries, List<Teamfight> teamfights,
            Set<Entry> reincarnationDeaths, Metadata meta) {
        if (teamfights.isEmpty()) {
            return;
        }

        int minStart = Integer.MAX_VALUE;
        int maxEnd = Integer.MIN_VALUE;
        for (Teamfight tf : teamfights) {
            if (tf.start < minStart) {
                minStart = tf.start;
            }
            if (tf.end > maxEnd) {
                maxEnd = tf.end;
            }
        }

        // Only retain interval entries that fall inside a teamfight window
        Map<Integer, Entry[]> intervalState = new HashMap<>();
        for (Entry e : entries) {
            if ("interval".equals(e.type) && e.time != null && e.time >= 0
                    && e.time >= minStart && e.time <= maxEnd
                    && isInAnyTeamfight(e.time, teamfights)) {
                Integer slot = e.slot != null ? e.slot : meta.hero_to_slot.get(e.unit);
                if (slot != null && slot >= 0 && slot < 10) {
                    intervalState.computeIfAbsent(e.time, k -> new Entry[10])[slot] = e;
                }
            }
        }

        for (Teamfight tf : teamfights) {
            Entry[] startSlots = intervalState.get(tf.start);
            Entry[] endSlots = intervalState.get(tf.end);
            if (startSlots != null && endSlots != null) {
                for (int ind = 0; ind < tf.players.size(); ind++) {
                    if (startSlots[ind] != null && endSlots[ind] != null) {
                        tf.players.get(ind).xp_start = startSlots[ind].xp;
                        tf.players.get(ind).xp_end = endSlots[ind].xp;
                    }
                }
            }
        }

        Map<String, Integer> heroToSlot = meta.hero_to_slot;
        for (Entry e : entries) {
            if (e.time == null || e.time < minStart || e.time > maxEnd || e.type == null) {
                continue;
            }

            switch (e.type) {
                case "DOTA_COMBATLOG_DEATH": {
                    if (e.targethero == null || !e.targethero || (e.targetillusion != null && e.targetillusion)) {
                        break;
                    }
                    if (reincarnationDeaths != null && reincarnationDeaths.contains(e)) {
                        break;
                    }
                    String key = computeIllusionString(e.targetname, e.targetillusion);
                    if (e.attackername != null && e.attackername.equals(key)
                            && (e.attackerillusion == null || !e.attackerillusion)) {
                        break;
                    }
                    Integer killerSlot = e.slot != null ? e.slot : heroToSlot.get(e.sourcename);
                    Integer victimSlot = heroToSlot.get(key);
                    Entry[] slotsAtTime = victimSlot != null && victimSlot >= 0 && victimSlot < 10
                            ? intervalState.get(e.time)
                            : null;
                    Entry intervalEntry = slotsAtTime != null ? slotsAtTime[victimSlot] : null;
                    for (Teamfight tf : teamfights) {
                        if (e.time >= tf.start && e.time <= tf.end) {
                            if (killerSlot != null && killerSlot >= 0 && killerSlot < tf.players.size()) {
                                tf.players.get(killerSlot).killed.merge(key, 1, Integer::sum);
                            }
                            if (intervalEntry != null && intervalEntry.x != null && intervalEntry.y != null) {
                                int rx = Math.round(roundCoord(intervalEntry.x));
                                int ry = Math.round(roundCoord(intervalEntry.y));
                                addPosData(tf.players.get(victimSlot).deaths_pos, rx, ry);
                                tf.players.get(victimSlot).deaths += 1;
                            }
                        }
                    }
                    break;
                }
                case "DOTA_COMBATLOG_BUYBACK": {
                    Integer slot = e.value;
                    if (slot != null && slot >= 0 && slot < 10) {
                        for (Teamfight tf : teamfights) {
                            if (e.time >= tf.start && e.time <= tf.end) {
                                tf.players.get(slot).buybacks += 1;
                            }
                        }
                    }
                    break;
                }
                case "DOTA_COMBATLOG_DAMAGE": {
                    if (e.targethero != null && e.targethero && (e.targetillusion == null || !e.targetillusion)) {
                        Integer slot = e.slot != null ? e.slot : heroToSlot.get(e.sourcename);
                        if (slot != null && slot >= 0 && slot < 10) {
                            for (Teamfight tf : teamfights) {
                                if (e.time >= tf.start && e.time <= tf.end) {
                                    tf.players.get(slot).damage += e.value;
                                }
                            }
                        }
                    }
                    break;
                }
                case "DOTA_COMBATLOG_HEAL": {
                    if (e.targethero != null && e.targethero && (e.targetillusion == null || !e.targetillusion)) {
                        Integer slot = e.slot != null ? e.slot : heroToSlot.get(e.sourcename);
                        if (slot != null && slot >= 0 && slot < 10) {
                            for (Teamfight tf : teamfights) {
                                if (e.time >= tf.start && e.time <= tf.end) {
                                    tf.players.get(slot).healing += e.value;
                                }
                            }
                        }
                    }
                    break;
                }
                case "DOTA_COMBATLOG_GOLD": {
                    Integer slot = heroToSlot.get(e.targetname);
                    if (slot != null && slot >= 0 && slot < 10) {
                        for (Teamfight tf : teamfights) {
                            if (e.time >= tf.start && e.time <= tf.end) {
                                tf.players.get(slot).gold_delta += e.value;
                            }
                        }
                    }
                    break;
                }
                case "DOTA_COMBATLOG_XP": {
                    Integer slot = heroToSlot.get(e.targetname);
                    if (slot != null && slot >= 0 && slot < 10) {
                        for (Teamfight tf : teamfights) {
                            if (e.time >= tf.start && e.time <= tf.end) {
                                tf.players.get(slot).xp_delta += e.value;
                            }
                        }
                    }
                    break;
                }
                case "DOTA_COMBATLOG_ABILITY": {
                    Integer slot = heroToSlot.get(e.attackername);
                    Integer playerSlot = slot != null ? meta.slot_to_player_slot.get(slot) : null;
                    if (playerSlot != null) {
                        int computedSlot = playerSlot % (128 - 5);
                        if (computedSlot >= 0 && computedSlot < 10) {
                            String abilityKey = translate(e.inflictor);
                            for (Teamfight tf : teamfights) {
                                if (e.time >= tf.start && e.time <= tf.end) {
                                    tf.players.get(computedSlot).ability_uses.merge(abilityKey, 1, Integer::sum);
                                }
                            }
                        }
                    }
                    break;
                }
                case "DOTA_COMBATLOG_ITEM": {
                    Integer slot = heroToSlot.get(e.attackername);
                    Integer playerSlot = slot != null ? meta.slot_to_player_slot.get(slot) : null;
                    if (playerSlot != null) {
                        int computedSlot = playerSlot % (128 - 5);
                        if (computedSlot >= 0 && computedSlot < 10) {
                            String itemKey = translate(e.inflictor);
                            for (Teamfight tf : teamfights) {
                                if (e.time >= tf.start && e.time <= tf.end) {
                                    tf.players.get(computedSlot).item_uses.merge(itemKey, 1, Integer::sum);
                                }
                            }
                        }
                    }
                    break;
                }
                default:
                    break;
            }
        }
    }

    private boolean isInAnyTeamfight(int time, List<Teamfight> teamfights) {
        for (Teamfight tf : teamfights) {
            if (time >= tf.start && time <= tf.end) {
                return true;
            }
        }
        return false;
    }

    private Metadata processMetadata(List<Entry> entries) {
        Metadata meta = new Metadata();
        Map<String, Integer> seenHeroUnit = new HashMap<>(16);

        for (Entry e : entries) {
            if ("interval".equals(e.type)) {
                if (e.hero_id != null) {
                    if (e.slot.equals(seenHeroUnit.get(e.unit))
                            && e.slot.equals(meta.hero_id_to_slot.get(e.hero_id))) {
                        continue;
                    }
                    seenHeroUnit.put(e.unit, e.slot);
                    String ending = e.unit.substring("CDOTA_Unit_Hero_".length());
                    String combatLogName = "npc_dota_hero_" + ending.toLowerCase();
                    String combatLogName2 = "npc_dota_hero" +
                            CAMEL_CASE_PATTERN.matcher(ending).replaceAll("_$1").toLowerCase();

                    meta.hero_to_slot.put(combatLogName, e.slot);
                    meta.hero_to_slot.put(combatLogName2, e.slot);
                    meta.hero_id_to_slot.put(e.hero_id, e.slot);
                }
            } else if ("player_slot".equals(e.type)) {
                meta.slot_to_player_slot.put(Integer.valueOf(e.key), e.value);
            }
        }

        return meta;
    }

    private Entry copyForExpand(Entry e, Metadata meta) {
        Entry copy = shallowCopy(e);
        if (copy.x != null) {
            copy.x = roundCoord(copy.x);
        }
        if (copy.y != null) {
            copy.y = roundCoord(copy.y);
        }
        if (copy.z != null) {
            copy.z = roundCoord(copy.z);
        }
        if (copy.key == null && copy.x != null && copy.y != null) {
            copy.key = "[" + Math.round(copy.x) + "," + Math.round(copy.y) + "]";
        }
        Integer slot = copy.slot != null ? copy.slot : meta.hero_to_slot.get(copy.unit);
        copy.slot = slot;
        copy.player_slot = slot != null ? meta.slot_to_player_slot.get(slot) : null;
        return copy;
    }

    private static float roundCoord(float v) {
        return Math.round(v * 10.0) / 10.0f;
    }

    private static PlayerData getPlayer(ParsedData container, Integer slot) {
        if (slot == null || slot < 0 || slot >= container.players.size()) {
            return null;
        }
        return container.players.get(slot);
    }

    private static void addPosData(Map<String, HashMap<String, Integer>> targetMap, int x, int y) {
        String xStr = Integer.toString(x);
        String yStr = Integer.toString(y);
        targetMap.computeIfAbsent(xStr, k -> new HashMap<>(4)).merge(yStr, 1, Integer::sum);
    }

    private static void addNestedMapInt(Map<String, HashMap<String, Integer>> map,
            String outerKey, String innerKey, int delta) {
        map.computeIfAbsent(outerKey, k -> new HashMap<>(8)).merge(innerKey, delta, Integer::sum);
    }

    private boolean isRadiant(int playerSlot) {
        return playerSlot < 128;
    }

    private String translate(String input) {
        if ("dota_unknown".equals(input)) {
            return null;
        }
        if (input != null && input.startsWith("item_")) {
            return input.substring(5);
        }
        return input;
    }

    private String computeIllusionString(String input, Boolean isIllusion) {
        if (isIllusion != null && isIllusion) {
            return "illusion_" + input;
        }
        return input != null ? input : "null";
    }

    public Entry shallowCopy(Entry entry) {
        try {
            return (Entry) entry.clone();
        } catch (CloneNotSupportedException ex) {
            throw new RuntimeException(ex);
        }
    }

    public <T> T deepCopy(T anObject, Class<T> classInfo) {
        String text = GSON.toJson(anObject);
        return GSON.fromJson(text, classInfo);
    }
}
