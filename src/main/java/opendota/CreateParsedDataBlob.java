package opendota;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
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
    public HashMap<Integer, Integer> slot_to_player_slot = new HashMap<Integer, Integer>();
    public HashMap<Integer, Integer> hero_id_to_slot = new HashMap<Integer, Integer>();
    public HashMap<String, HashMap<String, Integer>> ability_levels = new HashMap<String, HashMap<String, Integer>>();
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
    public List<TeamfightPlayer> players = new ArrayList<TeamfightPlayer>();

    public Teamfight() {
        for (int i = 0; i < 10; i++) {
            this.players.add(new TeamfightPlayer());
        }
    }
}

class TeamfightPlayer {
    public HashMap<String, HashMap<String, Integer>> deaths_pos = new HashMap<String, HashMap<String, Integer>>();
    public HashMap<String, Integer> ability_uses = new HashMap<>();
    public HashMap<String, Integer> ability_targets = new HashMap<>();
    public HashMap<String, Integer> item_uses = new HashMap<>();
    public HashMap<String, Integer> killed = new HashMap<>();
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

    private Gson g = new Gson();

    // Healing done to real (non-illusion) heroes, bucketed by slot and minute of
    // the event time, then emitted as a cumulative hero_healing_t series on minute
    // boundaries. Bucketed by event time in a pre-scan (rather than accumulated in
    // stream order) because combat log entries can appear in the stream after the
    // interval entry of the same game time, which would drop the final minute of
    // a match. hero_damage_t needs none of this: it samples the game's own counter.
    private Map<Integer, Map<Integer, Integer>> heroHealingMinuteBySlot = new HashMap<>();
    private Map<Integer, Integer> heroHealingCumBySlot = new HashMap<>();

    // Streaming state for createParsedDataBlob: expanded entries are fed to
    // populate() and the teamfight tracker as they are generated (see emit),
    // instead of materializing an expanded list that coexists with the
    // parsed data being built on top of it. One CreateParsedDataBlob
    // instance serves one parse, like the precompute fields below.
    private ParsedData blobContainer;
    private Metadata blobMeta;
    private TeamfightTracker teamfightTracker;

    // Events in (60*(k-1), 60*k] belong to bucket k so they are included in the
    // sample taken at the minute boundary 60*k
    private int minuteBucket(Integer time) {
        return Math.max(0, (int) Math.ceil(time / 60.0));
    }

    private void precomputeMinuteSeries(List<Entry> entries, Metadata meta) {
        for (Entry e : entries) {
            if (e.time == null || e.value == null) {
                continue;
            }
            // healing done to real (non-illusion) heroes other than yourself
            if ("DOTA_COMBATLOG_HEAL".equals(e.type)) {
                if (e.targethero == null || !e.targethero ||
                        (e.targetillusion != null && e.targetillusion) ||
                        e.targetname == null || e.targetname.equals(e.sourcename)) {
                    continue;
                }
                Integer sourceSlot = meta.hero_to_slot.get(e.sourcename);
                if (sourceSlot == null) {
                    continue;
                }
                heroHealingMinuteBySlot.computeIfAbsent(sourceSlot, k -> new HashMap<>())
                        .merge(minuteBucket(e.time), e.value, Integer::sum);
            }
        }
    }

    public ParsedData createParsedDataBlob(List<Entry> entries) {
        Metadata meta = processMetadata(entries);

        // processExpand streams each expanded entry into populate() and the
        // teamfight tracker (see emit) as it is generated; no expanded list
        // is materialized. The tracker attributes its buffered candidate
        // events once every teamfight window is known (finish).
        blobContainer = new ParsedData();
        blobMeta = meta;
        teamfightTracker = new TeamfightTracker(meta);
        processExpand(entries, meta);
        blobContainer.teamfights = teamfightTracker.finish();

        blobContainer.pauses = processPauses(entries);

        AllPlayersResult ap = processAllPlayers(entries, meta);
        blobContainer.radiant_gold_adv = ap.radiantGoldAdv;
        blobContainer.radiant_xp_adv = ap.radiantXpAdv;

        return blobContainer;
    }

    private void greevilsGreed(Entry e, ParsedData container, Metadata meta) {
        if ("killed".equals(e.type) && e.greevils_greed_stack != null) {
            String alchName = "npc_dota_hero_alchemist";
            Integer alchSlot = meta.hero_to_slot.get(alchName);
            if (alchSlot != null) {
                PlayerData alchPlayer = container.players.get(alchSlot);
                int goldBase = 3;
                int goldStack = e.greevils_greed_stack * 3;
                goldStack = Math.min(goldStack, 18);

                if (alchPlayer.performance_others == null) {
                    alchPlayer.performance_others = new HashMap<>();
                }
                alchPlayer.performance_others.put("greevils_greed_gold",
                        alchPlayer.performance_others.getOrDefault("greevils_greed_gold", 0) + goldBase + goldStack);
            }
        }
    }

    private void performanceOthers(Entry e, ParsedData container, Metadata meta) {
        greevilsGreed(e, container, meta);
    }

    private void populate(Entry e, ParsedData container, Metadata meta) {
        switch (e.type) {
            case "interval":
                break;
            case "player_slot":
                container.players.get(Integer.valueOf(e.key)).player_slot = e.value;
                break;
            case "chat":
            case "chatwheel":
                container.chat.add(deepCopy(e, Entry.class));
                break;
            case "cosmetics":
                Type mapType = new TypeToken<Map<String, Integer>>() {
                }.getType();
                container.cosmetics = g.fromJson(e.key, mapType);
                break;
            case "CHAT_MESSAGE_FIRSTBLOOD":
            case "CHAT_MESSAGE_COURIER_LOST":
            case "CHAT_MESSAGE_AEGIS":
            case "CHAT_MESSAGE_AEGIS_STOLEN":
            case "CHAT_MESSAGE_DENIED_AEGIS":
            case "CHAT_MESSAGE_ROSHAN_KILL":
            case "CHAT_MESSAGE_MINIBOSS_KILL":
            case "building_kill":
                container.objectives.add(deepCopy(e, Entry.class));
                break;
            case "ability_levels":
                if (!meta.ability_levels.containsKey(e.unit)) {
                    meta.ability_levels.put(e.unit, new HashMap<>());
                }
                meta.ability_levels.get(e.unit).put(e.key, e.level);
                break;
            default:
                if (e.slot == null || e.slot < 0 || e.slot >= container.players.size()) {
                    return;
                }
                PlayerData player = container.players.get(e.slot);

                if (e.posData != null && e.posData) {
                    handlePosData(e, player);
                } else if (e.max != null && e.max) {
                    handleMaxValue(e, player);
                } else if ("ability_targets".equals(e.type)) {
                    handleAbilityTargets(e, player);
                } else if ("damage_targets".equals(e.type)) {
                    handleDamageTargets(e, player);
                } else if ("stuns".equals(e.type)) {
                    player.stuns = e.floatValue;
                } else if ("obs_placed".equals(e.type)) {
                    player.obs_placed = e.value;
                } else if ("sen_placed".equals(e.type)) {
                    player.sen_placed = e.value;
                } else if ("creeps_stacked".equals(e.type)) {
                    player.creeps_stacked = e.value;
                } else if ("camps_stacked".equals(e.type)) {
                    player.camps_stacked = e.value;
                } else if ("rune_pickups".equals(e.type)) {
                    player.rune_pickups = e.value;
                } else if ("randomed".equals(e.type)) {
                    player.randomed = e.booleanValue;
                } else if ("repicked".equals(e.type)) {
                    player.repicked = e.booleanValue;
                } else if ("pred_vict".equals(e.type)) {
                    player.pred_vict = e.booleanValue;
                } else if ("firstblood_claimed".equals(e.type)) {
                    player.firstblood_claimed = e.value;
                } else if ("teamfight_participation".equals(e.type)) {
                    player.teamfight_participation = e.floatValue;
                } else if ("towers_killed".equals(e.type)) {
                    player.towers_killed = e.value;
                } else if ("roshans_killed".equals(e.type)) {
                    player.roshans_killed = e.value;
                } else if ("observers_placed".equals(e.type)) {
                    player.observers_placed = e.value;
                } else if (isArrayField(e.type)) {
                    handleArrayField(e, player);
                } else if (isMapField(e.type)) {
                    handleMapField(e, player, container, meta);
                } else {
                    throw new RuntimeException("populate: unhandled entry type " + e.type);
                }
                break;
        }
    }

    private void handlePosData(Entry e, PlayerData player) {
        Map<String, HashMap<String, Integer>> targetMap = getPlayerPosData(player, e.type);
        int[] coords = g.fromJson(e.key, int[].class);
        String x = String.valueOf(coords[0]);
        String y = String.valueOf(coords[1]);
        HashMap<String, Integer> targetX = targetMap.get(x);
        if (targetX == null) {
            targetMap.put(x, new HashMap<>());
        }
        targetMap.get(x).put(y, targetMap.get(x).getOrDefault(y, 0) + 1);
    }

    private void handleMaxValue(Entry e, PlayerData player) {
        if (player.max_hero_hit.value == null || e.value > player.max_hero_hit.value) {
            player.max_hero_hit = e;
        }
    }

    private void handleArrayField(Entry e, PlayerData player) {
        if ("neutral_item_history".equals(e.type)) {
            handleNeutralItemHistory(e, player.neutral_item_history);
        } else if (e.interval != null && e.interval) {
            List<Integer> targetList = getPlayerIntegerList(player, e.type);
            targetList.add(e.value);
        } else if (Arrays.asList("purchase_log", "kills_log", "deaths_log", "assists_log", "runes_log",
                "neutral_tokens_log").contains(e.type)) {
            Map<String, Object> obj = new HashMap<>();
            obj.put("time", e.time);
            obj.put("key", e.key);

            if ("purchase_log".equals(e.type)) {
                int maxCharges = "tango".equals(e.key) ? 3 : 1;
                if (e.charges != null && e.charges > maxCharges) {
                    obj.put("charges", e.charges);
                }
            }

            if ("kills_log".equals(e.type) && e.tracked_death != null) {
                obj.put("tracked_death", e.tracked_death);
                obj.put("tracked_sourcename", e.tracked_sourcename);
            }

            if ("kills_log".equals(e.type) && e.smoke != null) {
                obj.put("smoke", e.smoke);
            }

            if ("assists_log".equals(e.type) && e.ambiguous != null) {
                obj.put("ambiguous", e.ambiguous);
            }

            if ("deaths_log".equals(e.type)) {
                obj.put("gold_lost", e.gold_lost);
                obj.put("gold_fed", e.gold_fed);
                if (e.gold_fed_shared != null) {
                    obj.put("gold_fed_shared", e.gold_fed_shared);
                }
                if (e.time_dead != null) {
                    obj.put("time_dead", e.time_dead);
                }
            }

            if ("purchase_log".equals(e.type)) {
                player.purchase_log.add(obj);
            } else if ("kills_log".equals(e.type)) {
                player.kills_log.add(obj);
            } else if ("deaths_log".equals(e.type)) {
                lastDeathsLogObj = obj;
                player.deaths_log.add(obj);
            } else if ("assists_log".equals(e.type)) {
                player.assists_log.add(obj);
            } else if ("runes_log".equals(e.type)) {
                player.runes_log.add(obj);
            } else if ("neutral_tokens_log".equals(e.type)) {
                player.neutral_tokens_log.add(obj);
            }
        } else {
            List<Entry> targetList = getPlayerEntryList(player, e.type);
            targetList.add(shallowCopy(e));
        }
    }

    private void handleNeutralItemHistory(Entry e, List<Map<String, Object>> targetList) {
        String itemName = e.key.replaceAll("([A-Z])", "_$1").toLowerCase().replaceAll("__", "_");
        if (itemName.startsWith("_")) {
            itemName = itemName.substring(1);
        }
        if ("enhancement_timelss".equals(itemName)) {
            itemName = "enhancement_timeless";
        }

        Map<String, Object> existing = null;
        for (Map<String, Object> obj : targetList) {
            if (e.time.equals(obj.get("time"))) {
                existing = obj;
                break;
            }
        }

        if (existing == null) {
            existing = new HashMap<>();
            existing.put("time", e.time);
            targetList.add(existing);
        }

        if (e.isNeutralActiveDrop != null && e.isNeutralActiveDrop) {
            existing.put("item_neutral", itemName);
        }
        if (e.isNeutralPassiveDrop != null && e.isNeutralPassiveDrop) {
            existing.put("item_neutral_enhancement", itemName);
        }
    }

    private void handleAbilityTargets(Entry e, PlayerData player) {
        String[] keyParts = g.fromJson(e.key, String[].class);
        String ability = keyParts[0];
        String target = keyParts[1];

        if (!player.ability_targets.containsKey(ability)) {
            player.ability_targets.put(ability, new HashMap<>());
        }
        Map<String, Integer> targets = player.ability_targets.get(ability);
        targets.put(target, targets.getOrDefault(target, 0) + 1);
    }

    private void handleDamageTargets(Entry e, PlayerData player) {
        String[] keyParts = g.fromJson(e.key, String[].class);
        String ability = keyParts[0];
        String target = keyParts[1];

        if (!player.damage_targets.containsKey(ability)) {
            player.damage_targets.put(ability, new HashMap<>());
        }
        Map<String, Integer> targets = player.damage_targets.get(ability);
        targets.put(target, targets.getOrDefault(target, 0) + e.value);
    }

    private void handleMapField(Entry e, PlayerData player, ParsedData container, Metadata meta) {
        Map<String, Integer> targetMap = getPlayerMap(player, e.type);
        int value = e.value != null ? e.value : 1;
        targetMap.put(e.key, targetMap.getOrDefault(e.key, 0) + value);
        performanceOthers(e, container, meta);
    }

    private AllPlayersResult processAllPlayers(List<Entry> entries, Metadata meta) {
        Map<Integer, Integer> goldAdvTime = new HashMap<>();
        Map<Integer, Integer> xpAdvTime = new HashMap<>();

        for (Entry e : entries) {
            if (e.time >= 0 && e.time % 60 == 0 && "interval".equals(e.type)) {
                Integer playerSlot = meta.slot_to_player_slot.get(e.slot);
                if (playerSlot != null) {
                    int g = isRadiant(playerSlot) ? e.gold : -e.gold;
                    int x = isRadiant(playerSlot) ? e.xp : -e.xp;

                    goldAdvTime.put(e.time, goldAdvTime.getOrDefault(e.time, 0) + g);
                    xpAdvTime.put(e.time, xpAdvTime.getOrDefault(e.time, 0) + x);
                }
            }
        }

        List<Integer> radiantGoldAdv = new ArrayList<>();
        List<Integer> radiantXpAdv = new ArrayList<>();

        List<Integer> sortedKeys = new ArrayList<>(goldAdvTime.keySet());
        Collections.sort(sortedKeys);

        for (Integer key : sortedKeys) {
            radiantGoldAdv.add(goldAdvTime.get(key));
            radiantXpAdv.add(xpAdvTime.get(key));
        }

        AllPlayersResult result = new AllPlayersResult();
        result.radiantGoldAdv = radiantGoldAdv;
        result.radiantXpAdv = radiantXpAdv;

        return result;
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
        return (isIllusion != null && isIllusion ? "illusion_" : "") + input;
    }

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
    // death that finds it gone can be told apart from one that paid no bounty.
    // Values are deaths_log objects: populate() now runs as each entry is
    // expanded, so by the time a later death flags a shared bucket the
    // earlier death's entry has been converted to (and retained as) its map.
    private Map<String, Map<String, Object>> killGoldTakenBy = new HashMap<>();
    // the deaths_log object most recently created by populate(), captured so
    // handleDeathCombat can register it under lastKillGoldKey after expand
    private Map<String, Object> lastDeathsLogObj = null;
    private String lastKillGoldKey = null;
    private boolean sharedGoldFed = false;
    private Integer wkSlot = null;

    // assists_log: the parser reports the assist and death counters on the tick
    // they move, and the game credits an assist on the same tick it counts the
    // death, so every assist lands on a tick with the deaths it can belong to.
    // One death there settles it. With two, the player can't have assisted the
    // one they killed, and anyone the combat log lists on a death other than its
    // killer did get the assist. What is still left open is marked ambiguous.
    private List<Entry> assistLog = new ArrayList<>();
    private int ambiguousAssists = 0;

    // kills_log: when a tower or a creep lands the last hit on a hero, the
    // combat log has no hero as the attacker, but the game can still credit the
    // kill to a hero on the other side (the scoreboard counts it). That hero's
    // kill counter moves on the tick the death is counted, so the death's combat
    // log entry is mapped here to the slot credited with it
    private Map<Entry, Integer> creditedKiller = new IdentityHashMap<>();
    private int unpairedKills = 0;

    private void precomputeReincarnations(List<Entry> entries, Metadata meta) {
        wkSlot = meta.hero_to_slot.get(WK_HERO);
        Map<Integer, Integer> lastState = new HashMap<>();
        Map<Integer, Integer> deadSince = new HashMap<>();
        for (Entry e : entries) {
            if (e.time == null) {
                continue;
            }
            if (("CHAT_MESSAGE_AEGIS".equals(e.type) || "CHAT_MESSAGE_AEGIS_STOLEN".equals(e.type))
                    && e.player1 != null) {
                aegisPickupsBySlot.computeIfAbsent(e.player1, k -> new ArrayList<>())
                        .add(new int[] { e.time, 0 });
            } else if ("DOTA_COMBATLOG_MODIFIER_ADD".equals(e.type)
                    && WK_REINCARNATION_MODIFIER.equals(e.inflictor) && e.targetname != null) {
                Integer slot = meta.hero_to_slot.get(e.targetname);
                if (slot != null) {
                    reincarnationTimesBySlot.computeIfAbsent(slot, k -> new ArrayList<>()).add(e.time);
                }
            } else if ("DOTA_COMBATLOG_BUYBACK".equals(e.type) && e.value != null) {
                buybackTimesBySlot.computeIfAbsent(e.value, k -> new ArrayList<>()).add(e.time);
            } else if ("DOTA_COMBATLOG_GOLD".equals(e.type) && e.gold_reason != null
                    && e.targetname != null && e.value != null) {
                Integer slot = meta.hero_to_slot.get(e.targetname);
                Integer playerSlot = slot == null ? null : meta.slot_to_player_slot.get(slot);
                if (slot != null && e.gold_reason == GOLD_REASON_DEATH) {
                    deathGoldBySlot.computeIfAbsent(slot, k -> new HashMap<>())
                            .merge(e.time, Math.abs(e.value), Integer::sum);
                } else if (playerSlot != null && e.gold_reason == GOLD_REASON_HERO_KILL) {
                    killGoldByTeam.computeIfAbsent(isRadiant(playerSlot), k -> new HashMap<>())
                            .merge(e.time, e.value, Integer::sum);
                }
            } else if ("interval".equals(e.type) && e.slot != null && e.life_state != null) {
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
        }
        // deaths still open when the replay ends stay out of deadWindowsBySlot:
        // their length is unknown, so those deaths get no time_dead
    }

    private static class CountedDeath {
        Integer slot;
        Integer time;
        String victim;
        Integer killerSlot;
        List<Integer> listed;
        Entry logged;
    }

    private void precomputeAssists(List<Entry> entries, Metadata meta) {
        Map<Integer, List<Entry>> heroDeathsByTick = new HashMap<>();
        Map<Integer, List<Integer>> deathTicks = new HashMap<>();
        List<Entry> assistTicks = new ArrayList<>();
        List<Entry> killTicks = new ArrayList<>();
        for (Entry e : entries) {
            if ("assist_tick".equals(e.type)) {
                assistTicks.add(e);
            } else if ("kill_tick".equals(e.type)) {
                killTicks.add(e);
            } else if ("death_tick".equals(e.type)) {
                deathTicks.computeIfAbsent(e.tick, k -> new ArrayList<>()).add(e.slot);
            } else if ("DOTA_COMBATLOG_DEATH".equals(e.type) && e.tick != null
                    && (e.targetillusion == null || !e.targetillusion)) {
                heroDeathsByTick.computeIfAbsent(e.tick, k -> new ArrayList<>()).add(e);
            }
        }
        Map<Integer, List<CountedDeath>> countedByTick = new HashMap<>();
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
                countedByTick.computeIfAbsent(tick.getKey(), k -> new ArrayList<>()).add(death);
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
            List<CountedDeath> enemies = new ArrayList<>();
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
                List<CountedDeath> notKilled = new ArrayList<>();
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
                List<CountedDeath> listed = new ArrayList<>();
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
                Entry assist = new Entry();
                assist.time = death.time != null ? death.time : increment.time;
                assist.slot = increment.slot;
                assist.key = death.victim;
                assist.type = "assists_log";
                if (tied) {
                    assist.ambiguous = true;
                }
                assistLog.add(assist);
            }
        }
    }

    private void creditKillsWithoutHeroAttacker(List<Entry> killTicks,
            Map<Integer, List<CountedDeath>> countedByTick, Metadata meta) {
        Map<Integer, Map<Integer, Integer>> byTick = new HashMap<>();
        for (Entry k : killTicks) {
            byTick.computeIfAbsent(k.tick, t -> new HashMap<>()).merge(k.slot, k.value, Integer::sum);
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
        for (int offset : new int[] { 1, 0, 2 }) {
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

    private static final String SMOKE_MODIFIER = "modifier_smoke_of_deceit";
    // A kill still counts as made from smoke this many seconds after the
    // modifier broke: the smoke pops on proximity when the gank starts and the
    // kills land over the following fight. Calibrated against Stratz's isSmoke
    // label, whose flagged kills fall up to 29s after the break
    private static final int SMOKE_LINGER_SECONDS = 30;
    // Defensive close for windows with no remove event (smoke lasts up to 35s)
    private static final int SMOKE_MAX_SECONDS = 35;

    // Smoke of Deceit windows ([add, remove] of the modifier) by slot,
    // collected in a pre-scan keyed by event time because the combat log
    // entries around a kill are not strictly ordered in the stream
    private Map<Integer, List<int[]>> smokeWindowsBySlot = new HashMap<>();

    private void precomputeSmokeWindows(List<Entry> entries, Metadata meta) {
        Map<Integer, Integer> openSince = new HashMap<>();
        for (Entry e : entries) {
            if (!SMOKE_MODIFIER.equals(e.inflictor) || e.targetname == null || e.time == null) {
                continue;
            }
            Integer slot = meta.hero_to_slot.get(e.targetname);
            if (slot == null) {
                continue;
            }
            if ("DOTA_COMBATLOG_MODIFIER_ADD".equals(e.type)) {
                openSince.putIfAbsent(slot, e.time);
            } else if ("DOTA_COMBATLOG_MODIFIER_REMOVE".equals(e.type)) {
                Integer start = openSince.remove(slot);
                if (start != null) {
                    smokeWindowsBySlot.computeIfAbsent(slot, k -> new ArrayList<>())
                            .add(new int[] { start, e.time });
                }
            }
        }
        for (Map.Entry<Integer, Integer> open : openSince.entrySet()) {
            smokeWindowsBySlot.computeIfAbsent(open.getKey(), k -> new ArrayList<>())
                    .add(new int[] { open.getValue(), open.getValue() + SMOKE_MAX_SECONDS });
        }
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
        for (int dt : new int[] { 0, 1, -1, 2, -2 }) {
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
        for (int dt : new int[] { 0, 1, -1, 2, -2 }) {
            Integer v = byTime.remove(time + dt);
            if (v != null) {
                lastKillGoldKey = receivingTeamIsRadiant + ":" + (time + dt);
                return v;
            }
        }
        for (int dt : new int[] { 0, 1, -1, 2, -2 }) {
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

    // Streams expanded entries into populate()/the teamfight tracker via
    // expand()/expandOwned() instead of collecting them into a list.
    private void processExpand(List<Entry> entries, Metadata meta) {
        precomputeReincarnations(entries, meta);
        precomputeMinuteSeries(entries, meta);
        precomputeSmokeWindows(entries, meta);
        precomputeAssists(entries, meta);

        for (Entry e : entries) {
            String type = e.type;

            switch (type) {
                case "DOTA_COMBATLOG_DAMAGE":
                    handleDamageCombat(e, meta);
                    break;
                case "DOTA_COMBATLOG_HEAL":
                    handleHeal(e, meta);
                    break;
                case "DOTA_COMBATLOG_DEATH":
                    handleDeathCombat(e, meta);
                    break;
                case "DOTA_COMBATLOG_ABILITY":
                    handleAbility(e, meta);
                    break;
                case "DOTA_ABILITY_LEVEL":
                    handleAbilityLevel(e, meta);
                    break;
                case "DOTA_COMBATLOG_ITEM":
                    handleItemUse(e, meta);
                    break;
                case "DOTA_COMBATLOG_GOLD":
                    handleGold(e, meta);
                    break;
                case "DOTA_COMBATLOG_XP":
                    handleXp(e, meta);
                    break;
                case "DOTA_COMBATLOG_PURCHASE":
                    handlePurchase(e, meta);
                    break;
                case "DOTA_COMBATLOG_BUYBACK":
                    handleBuyback(e, meta);
                    break;
                case "DOTA_COMBATLOG_MULTIKILL":
                    handleMultikill(e, meta);
                    break;
                case "DOTA_COMBATLOG_KILLSTREAK":
                    handleKillstreak(e, meta);
                    break;
                case "pings":
                    handlePings(e, meta);
                    break;
                case "actions":
                    handleActions(e, meta);
                    break;
                case "CHAT_MESSAGE_RUNE_PICKUP":
                    handleRunePickup(e, meta);
                    break;
                case "CHAT_MESSAGE_RECONNECT":
                    handleReconnect(e, meta);
                    break;
                case "CHAT_MESSAGE_DISCONNECT_WAIT_FOR_RECONNECT":
                    handleDisconnect(e, meta);
                    break;
                case "CHAT_MESSAGE_FIRSTBLOOD":
                    handleFirstblood(e, meta);
                    break;
                case "CHAT_MESSAGE_AEGIS":
                    handleAegis(e, meta);
                    break;
                case "CHAT_MESSAGE_AEGIS_STOLEN":
                    handleAegisStolen(e, meta);
                    break;
                case "CHAT_MESSAGE_DENIED_AEGIS":
                    handleAegisDenied(e, meta);
                    break;
                case "CHAT_MESSAGE_ROSHAN_KILL":
                    handleRoshanKill(e, meta);
                    break;
                case "CHAT_MESSAGE_MINIBOSS_KILL":
                    handleMinibossKill(e, meta);
                    break;
                case "CHAT_MESSAGE_COURIER_LOST":
                    handleCourierLost(e, meta);
                    break;
                case "chat":
                    expand(e, meta);
                    break;
                case "chatwheel":
                    expand(e, meta);
                    break;
                case "interval":
                    handleInterval(e, meta);
                    break;
                case "obs":
                    handleObs(e, meta);
                    break;
                case "sen":
                    handleSen(e, meta);
                    break;
                case "obs_left":
                    handleObsLeft(e, meta);
                    break;
                case "sen_left":
                    handleSenLeft(e, meta);
                    break;
                case "epilogue":
                case "player_slot":
                case "cosmetics":
                    expand(e, meta);
                    break;
                case "neutral_token":
                    handleNeutralToken(e, meta);
                    break;
                case "neutral_item_history":
                    expand(e, meta);
                    break;
                default:
                    // System.err.println("expand: (WARNING) new entry type " + e.type);
                    break;
            }
        }

        // emitted after the loop because each assist is paired with its death by
        // the tick both counters moved, which the pre-scan resolves in full
        for (Entry assist : assistLog) {
            expand(assist, meta);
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
    }

    private void handleDamageCombat(Entry e, Metadata meta) {
        String unit = e.sourcename;
        String key = computeIllusionString(e.targetname, e.targetillusion);
        String inflictor = translate(e.inflictor);

        Entry damage = shallowCopy(e);
        damage.time = e.time;
        damage.value = e.value;
        damage.unit = unit;
        damage.key = key;
        damage.type = "damage";
        expandOwned(damage, meta);

        if (e.targethero != null && e.targethero &&
                (e.targetillusion == null || !e.targetillusion)) {

            Entry damageTaken = new Entry();
            damageTaken.time = e.time;
            damageTaken.value = e.value;
            damageTaken.unit = key;
            damageTaken.key = unit;
            damageTaken.type = "damage_taken";
            expandOwned(damageTaken, meta);

            Entry damageTargets = new Entry();
            damageTargets.value = e.value;
            damageTargets.unit = unit;
            damageTargets.key = "[\"" + inflictor + "\",\"" + translate(e.targetname) + "\"]";
            damageTargets.type = "damage_targets";
            expandOwned(damageTargets, meta);

            Entry heroHits = new Entry();
            heroHits.time = e.time;
            heroHits.value = 1;
            heroHits.unit = unit;
            heroHits.key = inflictor;
            heroHits.type = "hero_hits";
            expandOwned(heroHits, meta);

            if (!key.equals(unit)) {
                Entry damageInflictor = new Entry();
                damageInflictor.time = e.time;
                damageInflictor.value = e.value;
                damageInflictor.unit = unit;
                damageInflictor.key = inflictor;
                damageInflictor.type = "damage_inflictor";
                expandOwned(damageInflictor, meta);

                Entry maxHeroHit = new Entry();
                maxHeroHit.type = "max_hero_hit";
                maxHeroHit.time = e.time;
                maxHeroHit.max = true;
                maxHeroHit.inflictor = inflictor;
                maxHeroHit.unit = unit;
                maxHeroHit.key = key;
                maxHeroHit.value = e.value;
                expandOwned(maxHeroHit, meta);

                if (e.sourcename != null && e.sourcename.contains("npc_dota_hero_")) {
                    Entry damageInflictorReceived = new Entry();
                    damageInflictorReceived.time = e.time;
                    damageInflictorReceived.value = e.value;
                    damageInflictorReceived.type = "damage_inflictor_received";
                    damageInflictorReceived.unit = key;
                    damageInflictorReceived.key = inflictor;
                    expandOwned(damageInflictorReceived, meta);
                }
            }
        }
    }

    private void handleHeal(Entry e, Metadata meta) {
        Entry heal = shallowCopy(e);
        heal.time = e.time;
        heal.value = e.value;
        heal.unit = e.sourcename;
        heal.key = computeIllusionString(e.targetname, e.targetillusion);
        heal.type = "healing";
        expandOwned(heal, meta);
    }

    private void handleDeathCombat(Entry e, Metadata meta) {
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
            expandOwned(buildingKill, meta);
        }

        if (consumeReincarnationDeath(meta.hero_to_slot.get(key), e.time)) {
            return;
        }

        if (e.targethero != null && e.targethero &&
                (e.targetillusion == null || !e.targetillusion)) {
            // deaths_log includes self-kills (e.g. Techies suicide): the death is
            // real (it counts on the scoreboard and loses gold) even though no
            // kill is credited below
            Entry deathLog = new Entry();
            deathLog.time = e.time;
            deathLog.unit = key;
            deathLog.key = unit;
            deathLog.type = "deaths_log";
            Integer victimSlot = meta.hero_to_slot.get(key);
            Integer victimPlayerSlot = victimSlot == null ? null : meta.slot_to_player_slot.get(victimSlot);
            deathLog.gold_lost = lookupDeathGold(victimSlot, e.time);
            lastKillGoldKey = null;
            sharedGoldFed = false;
            // a suicide pays the other side nothing, so it must not take the
            // bucket for its second: another death there earned it
            boolean suicide = e.attackername != null && e.attackername.equals(key)
                    && (e.attackerillusion == null || !e.attackerillusion);
            deathLog.gold_fed = suicide ? 0 : lookupKillGold(
                    victimPlayerSlot == null ? null : !isRadiant(victimPlayerSlot), e.time);
            deathLog.gold_fed_shared = sharedGoldFed ? Boolean.TRUE : null;
            deathLog.time_dead = lookupTimeDead(victimSlot, e.time);
            lastDeathsLogObj = null;
            expandOwned(deathLog, meta);
            if (lastKillGoldKey != null) {
                // populate() created this death's deaths_log object during
                // expand (a sentinel stands in if the slot was invalid and
                // none was created, preserving shared-flagging for later
                // deaths in the same second)
                killGoldTakenBy.put(lastKillGoldKey,
                        lastDeathsLogObj != null ? lastDeathsLogObj : new HashMap<>());
            }
        }

        // Suicides (e.g. Techies) are not kills, but only when the attacker is
        // the victim itself: an illusion OF the victim landing the killing blow
        // (Dark Portrait, Disruption, Wall of Replica) has the same unit name
        // while the kill belongs to the illusion's owner, which sourcename
        // already resolves to
        if (e.attackername != null && e.attackername.equals(key)
                && (e.attackerillusion == null || !e.attackerillusion)) {
            return;
        }

        // the combat log flags the Spirit Bear as a hero too, but killing it
        // isn't a hero kill on the scoreboard
        if (e.targethero != null && e.targethero &&
                (e.targetillusion == null || !e.targetillusion)
                && key != null && key.startsWith("npc_dota_hero_")) {

            Entry killLog = new Entry();
            killLog.time = e.time;
            killLog.unit = unit;
            killLog.key = key;
            killLog.tracked_death = e.tracked_death;
            killLog.tracked_sourcename = e.tracked_sourcename;
            Integer killerSlot = meta.hero_to_slot.get(unit);
            if (killerSlot == null && creditedKiller.containsKey(e)) {
                // a tower or creep kill the game credited to a hero
                killerSlot = creditedKiller.get(e);
                killLog.slot = killerSlot;
            }
            if (wasSmoked(killerSlot, e.time)) {
                killLog.smoke = true;
            }
            killLog.type = "kills_log";
            expandOwned(killLog, meta);

            Entry killedBy = new Entry();
            killedBy.time = e.time;
            killedBy.unit = key;
            killedBy.key = unit;
            killedBy.type = "killed_by";
            expandOwned(killedBy, meta);
        }

        Entry killed = shallowCopy(e);
        killed.time = e.time;
        killed.unit = unit;
        killed.key = key;
        killed.type = "killed";
        killed.value = 1;
        killed.tracked_death = e.tracked_death;
        killed.tracked_sourcename = e.tracked_sourcename;
        killed.greevils_greed_stack = e.greevils_greed_stack;
        expandOwned(killed, meta);
    }

    private void handleAbility(Entry e, Metadata meta) {
        Entry abilityUse = new Entry();
        abilityUse.time = e.time;
        abilityUse.unit = e.attackername;
        abilityUse.key = translate(e.inflictor);
        abilityUse.type = "ability_uses";
        expandOwned(abilityUse, meta);

        if (e.targethero != null && e.targethero &&
                (e.targetillusion == null || !e.targetillusion)) {
            Entry abilityTarget = new Entry();
            abilityTarget.time = e.time;
            abilityTarget.unit = e.attackername;
            abilityTarget.key = "[\"" + translate(e.inflictor) + "\",\"" + translate(e.targetname) + "\"]";
            abilityTarget.type = "ability_targets";
            expandOwned(abilityTarget, meta);
        }
    }

    private void handleAbilityLevel(Entry e, Metadata meta) {
        Entry abilityLevel = new Entry();
        abilityLevel.time = e.time;
        abilityLevel.unit = e.targetname;
        abilityLevel.level = e.abilitylevel;
        abilityLevel.key = translate(e.valuename);
        abilityLevel.type = "ability_levels";
        expandOwned(abilityLevel, meta);
    }

    private void handleItemUse(Entry e, Metadata meta) {
        Entry itemUse = new Entry();
        itemUse.time = e.time;
        itemUse.unit = e.attackername;
        itemUse.key = translate(e.inflictor);
        itemUse.type = "item_uses";
        expandOwned(itemUse, meta);
    }

    private void handleGold(Entry e, Metadata meta) {
        Entry goldReason = new Entry();
        goldReason.time = e.time;
        goldReason.value = e.value;
        goldReason.unit = e.targetname;
        goldReason.key = String.valueOf(e.gold_reason);
        goldReason.type = "gold_reasons";
        expandOwned(goldReason, meta);
    }

    private void handleXp(Entry e, Metadata meta) {
        Entry xpReason = new Entry();
        xpReason.time = e.time;
        xpReason.value = e.value;
        xpReason.unit = e.targetname;
        xpReason.key = String.valueOf(e.xp_reason);
        xpReason.type = "xp_reasons";
        expandOwned(xpReason, meta);
    }

    private void handlePurchase(Entry e, Metadata meta) {
        String unit = e.targetname;
        String key = translate(e.valuename);

        Entry purchase = new Entry();
        purchase.time = e.time;
        purchase.value = 1;
        purchase.unit = unit;
        purchase.key = key;
        purchase.charges = e.charges;
        purchase.type = "purchase";
        expandOwned(purchase, meta);

        if (key != null && !key.startsWith("recipe_")) {
            Entry purchaseLog = new Entry();
            purchaseLog.time = e.time;
            purchaseLog.value = 1;
            purchaseLog.unit = unit;
            purchaseLog.key = key;
            purchaseLog.charges = e.charges;
            purchaseLog.type = "purchase_log";
            expandOwned(purchaseLog, meta);
        }
    }

    private void handleBuyback(Entry e, Metadata meta) {
        Entry buyback = new Entry();
        buyback.time = e.time;
        buyback.slot = e.value;
        buyback.type = "buyback_log";
        expandOwned(buyback, meta);
    }

    private void handleMultikill(Entry e, Metadata meta) {
        Entry multikill = new Entry();
        multikill.time = e.time;
        multikill.value = 1;
        multikill.unit = e.attackername;
        multikill.key = String.valueOf(e.value);
        multikill.type = "multi_kills";
        expandOwned(multikill, meta);
    }

    private void handleKillstreak(Entry e, Metadata meta) {
        Entry killstreak = new Entry();
        killstreak.time = e.time;
        killstreak.value = 1;
        killstreak.unit = e.attackername;
        killstreak.key = String.valueOf(e.value);
        killstreak.type = "kill_streaks";
        expandOwned(killstreak, meta);
    }

    private void handlePings(Entry e, Metadata meta) {
        Entry ping = new Entry();
        ping.time = e.time;
        ping.type = "pings";
        ping.slot = e.slot;
        ping.key = "0";
        expandOwned(ping, meta);
    }

    private void handleActions(Entry e, Metadata meta) {
        Entry action = new Entry();
        action.time = e.time;
        action.type = e.type;
        action.slot = e.slot;
        action.key = e.key;
        action.value = 1;
        expandOwned(action, meta);
    }

    private void handleRunePickup(Entry e, Metadata meta) {
        Entry rune = new Entry();
        rune.time = e.time;
        rune.value = 1;
        rune.type = "runes";
        rune.slot = e.player1;
        rune.key = String.valueOf(e.value);
        expandOwned(rune, meta);

        Entry runeLog = new Entry();
        runeLog.time = e.time;
        runeLog.key = String.valueOf(e.value);
        runeLog.slot = e.player1;
        runeLog.type = "runes_log";
        expandOwned(runeLog, meta);
    }

    private void handleReconnect(Entry e, Metadata meta) {
        Entry reconnect = new Entry();
        reconnect.time = e.time;
        reconnect.type = "connection_log";
        reconnect.slot = e.player1;
        reconnect.event = "reconnect";
        expandOwned(reconnect, meta);
    }

    private void handleDisconnect(Entry e, Metadata meta) {
        Entry disconnect = new Entry();
        disconnect.time = e.time;
        disconnect.type = "connection_log";
        disconnect.slot = e.player1;
        disconnect.event = "disconnect";
        expandOwned(disconnect, meta);
    }

    private void handleFirstblood(Entry e, Metadata meta) {
        Entry firstblood = new Entry();
        firstblood.time = e.time;
        firstblood.type = e.type;
        firstblood.slot = e.player1;
        firstblood.key = String.valueOf(e.player2);
        expandOwned(firstblood, meta);
    }

    private void handleAegis(Entry e, Metadata meta) {
        Entry aegis = new Entry();
        aegis.time = e.time;
        aegis.type = e.type;
        aegis.slot = e.player1;
        expandOwned(aegis, meta);
    }

    private void handleAegisStolen(Entry e, Metadata meta) {
        Entry aegisStolen = new Entry();
        aegisStolen.time = e.time;
        aegisStolen.type = e.type;
        aegisStolen.slot = e.player1;
        expandOwned(aegisStolen, meta);
    }

    private void handleAegisDenied(Entry e, Metadata meta) {
        Entry aegisDenied = new Entry();
        aegisDenied.time = e.time;
        aegisDenied.type = e.type;
        aegisDenied.slot = e.player1;
        expandOwned(aegisDenied, meta);
    }

    private void handleRoshanKill(Entry e, Metadata meta) {
        Entry roshanKill = new Entry();
        roshanKill.time = e.time;
        roshanKill.type = e.type;
        roshanKill.team = e.player1;
        expandOwned(roshanKill, meta);
    }

    private void handleMinibossKill(Entry e, Metadata meta) {
        Entry minibossKill = new Entry();
        minibossKill.time = e.time;
        minibossKill.type = e.type;
        minibossKill.slot = e.player1;
        minibossKill.team = e.value;
        expandOwned(minibossKill, meta);
    }

    private void handleCourierLost(Entry e, Metadata meta) {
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
        expandOwned(courierLost, meta);
    }

    private void handleObs(Entry e, Metadata meta) {
        if (e.x != null && e.y != null) {
            Entry obs = shallowCopy(e);
            obs.time = e.time;
            obs.slot = e.slot;
            obs.key = e.key;
            obs.x = e.x;
            obs.y = e.y;
            obs.type = "obs";
            obs.posData = true;
            expandOwned(obs, meta);
        }

        Entry obsLog = shallowCopy(e);
        obsLog.time = e.time;
        obsLog.slot = e.slot;
        obsLog.key = e.key;
        obsLog.type = "obs_log";
        expandOwned(obsLog, meta);
    }

    private void handleSen(Entry e, Metadata meta) {
        if (e.x != null && e.y != null) {
            Entry sen = shallowCopy(e);
            sen.time = e.time;
            sen.slot = e.slot;
            sen.key = e.key;
            sen.x = e.x;
            sen.y = e.y;
            sen.type = "sen";
            sen.posData = true;
            expandOwned(sen, meta);
        }

        Entry senLog = shallowCopy(e);
        senLog.time = e.time;
        senLog.slot = e.slot;
        senLog.key = e.key;
        senLog.type = "sen_log";
        expandOwned(senLog, meta);
    }

    private void handleObsLeft(Entry e, Metadata meta) {
        Entry obsLeft = shallowCopy(e);
        obsLeft.time = e.time;
        obsLeft.slot = e.slot;
        obsLeft.key = e.key;
        obsLeft.type = "obs_left_log";
        expandOwned(obsLeft, meta);
    }

    private void handleSenLeft(Entry e, Metadata meta) {
        Entry senLeft = shallowCopy(e);
        senLeft.time = e.time;
        senLeft.slot = e.slot;
        senLeft.key = e.key;
        senLeft.type = "sen_left_log";
        expandOwned(senLeft, meta);
    }

    private void handleNeutralToken(Entry e, Metadata meta) {
        Entry neutralToken = shallowCopy(e);
        neutralToken.time = e.time;
        neutralToken.slot = e.slot;
        neutralToken.key = e.key;
        neutralToken.type = "neutral_tokens_log";
        expandOwned(neutralToken, meta);
    }

    private void handleInterval(Entry e, Metadata meta) {
        if (e.time >= 0) {
            expand(e, meta);

            String[] fields = { "stuns", "life_state", "obs_placed", "sen_placed",
                    "creeps_stacked", "camps_stacked", "rune_pickups", "randomed",
                    "repicked", "pred_vict", "firstblood_claimed", "teamfight_participation",
                    "towers_killed", "roshans_killed", "observers_placed" };

            for (String field : fields) {
                Entry fieldEntry = new Entry();
                fieldEntry.time = e.time;
                fieldEntry.slot = e.slot;
                fieldEntry.type = field;
                fieldEntry.key = field;

                switch (field) {
                    case "life_state":
                        fieldEntry.key = String.valueOf(e.life_state);
                        fieldEntry.value = 1;
                        break;
                    case "stuns":
                        fieldEntry.floatValue = e.stuns;
                        break;
                    case "obs_placed":
                        fieldEntry.value = e.obs_placed;
                        break;
                    case "sen_placed":
                        fieldEntry.value = e.sen_placed;
                        break;
                    case "creeps_stacked":
                        fieldEntry.value = e.creeps_stacked;
                        break;
                    case "camps_stacked":
                        fieldEntry.value = e.camps_stacked;
                        break;
                    case "rune_pickups":
                        fieldEntry.value = e.rune_pickups;
                        break;
                    case "randomed":
                        fieldEntry.booleanValue = e.randomed;
                        break;
                    case "repicked":
                        fieldEntry.booleanValue = e.repicked;
                        break;
                    case "pred_vict":
                        fieldEntry.booleanValue = e.pred_vict;
                        break;
                    case "firstblood_claimed":
                        fieldEntry.value = e.firstblood_claimed;
                        break;
                    case "teamfight_participation":
                        fieldEntry.floatValue = e.teamfight_participation;
                        break;
                    case "towers_killed":
                        fieldEntry.value = e.towers_killed;
                        break;
                    case "roshans_killed":
                        fieldEntry.value = e.roshans_killed;
                        break;
                    case "observers_placed":
                        fieldEntry.value = e.observers_placed;
                        break;
                    default:
                        throw new RuntimeException("expand: unhandled interval field " + field);
                }

                expandOwned(fieldEntry, meta);
            }

            if (e.time % 60 == 0) {
                addIntervalData(e, meta, "times", e.time);
                addIntervalData(e, meta, "gold_t", e.gold);
                addIntervalData(e, meta, "xp_t", e.xp);
                addIntervalData(e, meta, "lh_t", e.lh);
                addIntervalData(e, meta, "dn_t", e.denies);
                if (e.networth != null) {
                    // not present in old replays; leave the array empty rather than filling with nulls
                    addIntervalData(e, meta, "networth_t", e.networth);
                }
                if (e.camps_stacked != null) {
                    // not present in old replays; leave the array empty rather than filling with nulls
                    addIntervalData(e, meta, "camps_stacked_t", e.camps_stacked);
                }
                if (e.tower_damage != null) {
                    // not present in old replays; leave the array empty rather than filling with nulls
                    addIntervalData(e, meta, "tower_damage_t", e.tower_damage);
                }
                int minuteIdx = e.time / 60;
                if (e.hero_damage != null) {
                    // the game's own hero damage counter; not present in old replays,
                    // which leave the array empty rather than filling with nulls
                    addIntervalData(e, meta, "hero_damage_t", e.hero_damage);
                }
                int healCum = heroHealingCumBySlot.getOrDefault(e.slot, 0)
                        + heroHealingMinuteBySlot.getOrDefault(e.slot, Collections.emptyMap())
                                .getOrDefault(minuteIdx, 0);
                heroHealingCumBySlot.put(e.slot, healCum);
                addIntervalData(e, meta, "hero_healing_t", healCum);
            }
        }

        if (e.time <= 600 && e.x != null && e.y != null) {
            Entry lanePos = new Entry();
            lanePos.time = e.time;
            lanePos.slot = e.slot;
            lanePos.type = "lane_pos";
            lanePos.key = "[" + Math.round(e.x) + "," + Math.round(e.y) + "]";
            lanePos.posData = true;
            expandOwned(lanePos, meta);
        }
    }

    private void addIntervalData(Entry e, Metadata meta,
            String type, Integer value) {
        Entry interval = new Entry();
        interval.time = e.time;
        interval.slot = e.slot;
        interval.interval = true;
        interval.type = type;
        interval.value = value;
        expandOwned(interval, meta);
    }

    // Rounds coordinates, derives the position key, and resolves the slot
    // the entry belongs to. Mutates e's coordinates/key, as expand always
    // has; slot/player_slot are left for the caller to stamp (on the entry
    // itself, or on its clone).
    private Integer prepareExpand(Entry e, Metadata meta) {
        if (e.x != null) {
            e.x = Math.round(e.x * 10.0) / 10.0f;
        }
        if (e.y != null) {
            e.y = Math.round(e.y * 10.0) / 10.0f;
        }
        if (e.z != null) {
            e.z = Math.round(e.z * 10.0) / 10.0f;
        }

        if (e.key == null && e.x != null && e.y != null) {
            e.key = "[" + Math.round(e.x) + "," + Math.round(e.y) + "]";
        }

        return e.slot != null ? e.slot : meta.hero_to_slot.get(e.unit);
    }

    private Integer playerSlotFor(Integer slot, Metadata meta) {
        return slot != null ? meta.slot_to_player_slot.get(slot) : null;
    }

    // Feeds one expanded entry to its consumers, in the order the former
    // two-phase design did per entry: populate() first, then teamfights.
    private void emit(Entry e) {
        populate(e, blobContainer, blobMeta);
        teamfightTracker.accept(e);
    }

    // For entries the caller does not own (original parse entries, assists):
    // stamp slot/player_slot on a clone and emit that, leaving the
    // original's slot fields untouched.
    private Entry expand(Entry e, Metadata meta) {
        Integer slot = prepareExpand(e, meta);

        Entry expanded = shallowCopy(e);
        expanded.slot = slot;
        expanded.player_slot = playerSlotFor(slot, meta);
        emit(expanded);
        return expanded;
    }

    // For entries created by the expand handlers themselves (fresh or
    // shallow-copied from a combat entry solely for expansion): stamp and
    // emit the entry itself instead of cloning it a second time.
    private Entry expandOwned(Entry e, Metadata meta) {
        Integer slot = prepareExpand(e, meta);
        e.slot = slot;
        e.player_slot = playerSlotFor(slot, meta);
        emit(e);
        return e;
    }

    private Metadata processMetadata(List<Entry> entries) {
        Metadata meta = new Metadata();

        for (Entry e : entries) {
            if ("interval".equals(e.type)) {
                if (e.hero_id != null) {
                    String ending = e.unit.substring("CDOTA_Unit_Hero_".length());
                    String combatLogName = "npc_dota_hero_" + ending.toLowerCase();
                    String combatLogName2 = "npc_dota_hero" +
                            ending.replaceAll("([A-Z])", "_$1").toLowerCase();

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

    private List<Pause> processPauses(List<Entry> entries) {
        List<Pause> pauses = new ArrayList<>();

        for (Entry e : entries) {
            if ("game_paused".equals(e.type) &&
                    "pause_duration".equals(e.key) &&
                    e.value != null && e.value > 0) {

                Pause pause = new Pause();
                pause.time = e.time;
                pause.duration = e.value;
                pauses.add(pause);
            }
        }

        return pauses;
    }

    // Entry types buffered for per-teamfight attribution in TeamfightTracker.finish().
    private static final Set<String> TEAMFIGHT_ENTRY_TYPES = new HashSet<>(Arrays.asList(
            "killed", "buyback_log", "damage", "healing", "gold_reasons", "xp_reasons",
            "ability_uses", "item_uses"));

    // Compact stand-in for a teamfight-relevant expanded entry, buffered
    // until finish() can attribute it: only the fields attribution reads.
    private record TfEvent(String type, Integer time, Integer slot, Integer playerSlot, String key,
            Integer value, Boolean targethero, Boolean targetillusion) {
    }

    // Teamfight detection/attribution, fed each expanded entry as it is
    // generated (see emit) instead of rescanning a materialized expanded
    // list. Window detection and interval-state collection run streaming in
    // accept(), exactly as the first loop of the former processTeamfights
    // did; candidate events are buffered as TfEvents and attributed in
    // finish(), once every window is known -- the same attribution the
    // former final loop over the expanded list performed, in the same order.
    private final class TeamfightTracker {
        private Teamfight currTeamfight = null;
        private final List<Teamfight> teamfights = new ArrayList<>();
        private final Map<Integer, Map<Integer, Entry>> intervalState = new HashMap<>();
        private final List<TfEvent> buffered = new ArrayList<>();
        private final int teamfightCooldown = 15;
        private final Metadata meta;

        TeamfightTracker(Metadata meta) {
            this.meta = meta;
        }

        void accept(Entry e) {
            if ("killed".equals(e.type) && e.targethero != null && e.targethero && e.targetillusion != null
                    && !e.targetillusion) {
                if (currTeamfight == null) {
                    currTeamfight = new Teamfight();
                    currTeamfight.start = e.time - teamfightCooldown;
                    currTeamfight.end = null;
                    currTeamfight.last_death = e.time;
                    currTeamfight.deaths = 0;
                    currTeamfight.players = new ArrayList<>();
                    for (int i = 0; i < 10; i++) {
                        currTeamfight.players.add(new TeamfightPlayer());
                    }
                }

                currTeamfight.last_death = e.time;
                currTeamfight.deaths += 1;

            } else if ("interval".equals(e.type)) {
                if (!intervalState.containsKey(e.time)) {
                    intervalState.put(e.time, new HashMap<>());
                }
                intervalState.get(e.time).put(e.slot, e);

                if (currTeamfight != null && e.time - currTeamfight.last_death >= teamfightCooldown) {
                    currTeamfight.end = e.time;
                    teamfights.add(deepCopy(currTeamfight, Teamfight.class));
                    currTeamfight = null;
                }
            }

            if (TEAMFIGHT_ENTRY_TYPES.contains(e.type)) {
                buffered.add(new TfEvent(e.type, e.time, e.slot, e.player_slot, e.key, e.value,
                        e.targethero, e.targetillusion));
            }
        }

        List<Teamfight> finish() {
            List<Teamfight> result = teamfights.stream()
                    .filter(tf -> tf.deaths >= 3)
                    .collect(Collectors.toList());

            for (Teamfight tf : result) {
                for (int ind = 0; ind < tf.players.size(); ind++) {
                    if (intervalState.containsKey(tf.start) && intervalState.get(tf.start).containsKey(ind) &&
                            intervalState.containsKey(tf.end) && intervalState.get(tf.end).containsKey(ind)) {
                        tf.players.get(ind).xp_start = intervalState.get(tf.start).get(ind).xp;
                        tf.players.get(ind).xp_end = intervalState.get(tf.end).get(ind).xp;
                    }
                }
            }

            Map<String, Integer> heroToSlot = meta.hero_to_slot;
            for (TfEvent ev : buffered) {
                for (Teamfight tf : result) {
                    if (ev.time() >= tf.start && ev.time() <= tf.end) {
                        if ("killed".equals(ev.type()) && ev.targethero() != null && ev.targethero() &&
                                (ev.targetillusion() == null || !ev.targetillusion())) {

                            // populateTeamfight reads only type/slot/key of its
                            // entry (time is set for completeness); killed
                            // events are few, so a transient entry is fine here
                            Entry killed = new Entry();
                            killed.time = ev.time();
                            killed.slot = ev.slot();
                            killed.type = ev.type();
                            killed.key = ev.key();
                            populateTeamfight(killed, tf, meta);

                            Integer slot = heroToSlot.get(ev.key());
                            if (slot != null && intervalState.containsKey(ev.time()) &&
                                    intervalState.get(ev.time()).containsKey(slot)) {

                                Entry intervalEntry = intervalState.get(ev.time()).get(slot);
                                if (intervalEntry.x != null && intervalEntry.y != null) {
                                    Entry deathPos = new Entry();
                                    deathPos.time = ev.time();
                                    deathPos.slot = slot;
                                    deathPos.type = "deaths_pos";
                                    deathPos.key = "[" + Math.round(intervalEntry.x) + ","
                                            + Math.round(intervalEntry.y) + "]";
                                    deathPos.posData = true;
                                    populateTeamfight(deathPos, tf, meta);

                                    tf.players.get(slot).deaths += 1;
                                }
                            }

                        } else if ("buyback_log".equals(ev.type())) {
                            if (ev.slot() != null && ev.slot() < tf.players.size()) {
                                tf.players.get(ev.slot()).buybacks += 1;
                            }

                        } else if ("damage".equals(ev.type())) {
                            if (ev.targethero() != null && ev.targethero() &&
                                    (ev.targetillusion() == null || !ev.targetillusion())) {
                                if (ev.slot() != null && ev.slot() < tf.players.size()) {
                                    tf.players.get(ev.slot()).damage += ev.value();
                                }
                            }

                        } else if ("healing".equals(ev.type())) {
                            if (ev.targethero() != null && ev.targethero() &&
                                    (ev.targetillusion() == null || !ev.targetillusion())) {
                                if (ev.slot() != null && ev.slot() < tf.players.size()) {
                                    tf.players.get(ev.slot()).healing += ev.value();
                                }
                            }

                        } else if ("gold_reasons".equals(ev.type()) || "xp_reasons".equals(ev.type())) {
                            if (ev.slot() != null && ev.slot() < tf.players.size()) {
                                if ("gold_reasons".equals(ev.type())) {
                                    tf.players.get(ev.slot()).gold_delta += ev.value();
                                } else {
                                    tf.players.get(ev.slot()).xp_delta += ev.value();
                                }
                            }

                        } else if ("ability_uses".equals(ev.type()) || "item_uses".equals(ev.type())) {
                            if (ev.playerSlot() != null) {
                                int computedSlot = ev.playerSlot() % (128 - 5);
                                if (computedSlot < tf.players.size()) {
                                    TeamfightPlayer tfPlayer = tf.players.get(computedSlot);
                                    if ("ability_uses".equals(ev.type())) {
                                        tfPlayer.ability_uses.put(ev.key(),
                                                tfPlayer.ability_uses.getOrDefault(ev.key(), 0) + 1);
                                    } else {
                                        tfPlayer.item_uses.put(ev.key(),
                                                tfPlayer.item_uses.getOrDefault(ev.key(), 0) + 1);
                                    }
                                }
                            }
                        }
                    }
                }
            }

            return result;
        }
    }

    private void populateTeamfight(Entry e, Teamfight container, Metadata meta) {
        switch (e.type) {
            case "killed":
                if (e.slot != null && e.slot < container.players.size()) {
                    TeamfightPlayer player = container.players.get(e.slot);
                    player.killed.put(e.key, player.killed.getOrDefault(e.key, 0) + 1);
                }
                break;
            case "deaths_pos":
                if (e.slot != null && e.slot < container.players.size()) {
                    handlePosDataTeamfight(e, container.players.get(e.slot));
                }
                break;
            default:
                throw new RuntimeException("populateTeamfight: unhandled type " + e.type);
        }
    }

    private void handlePosDataTeamfight(Entry e, TeamfightPlayer player) {
        int[] coords = g.fromJson(e.key, int[].class);
        int x = coords[0];
        int y = coords[1];

        if (!player.deaths_pos.containsKey(String.valueOf(x))) {
            player.deaths_pos.put(String.valueOf(x), new HashMap<>());
        }
        Map<String, Integer> yMap = player.deaths_pos.get(String.valueOf(x));
        yMap.put(String.valueOf(y), yMap.getOrDefault(String.valueOf(y), 0) + 1);
    }

    // Helper methods
    private boolean isArrayField(String type) {
        return Arrays.asList("times", "gold_t", "lh_t", "dn_t", "xp_t", "networth_t",
                "camps_stacked_t", "tower_damage_t", "hero_damage_t", "hero_healing_t", "obs_log",
                "sen_log", "obs_left_log", "sen_left_log", "purchase_log", "kills_log",
                "deaths_log", "assists_log", "buyback_log", "runes_log", "connection_log",
                "neutral_tokens_log",
                "neutral_item_history").contains(type);
    }

    private boolean isMapField(String type) {
        return Arrays.asList("obs", "sen", "actions", "pings", "purchase",
                "gold_reasons", "xp_reasons", "killed", "item_uses", "ability_uses",
                "damage", "damage_taken", "damage_inflictor", "runes", "killed_by",
                "kill_streaks", "multi_kills", "life_state", "healing",
                "damage_inflictor_received", "hero_hits").contains(type);
    }

    private Map<String, HashMap<String, Integer>> getPlayerPosData(PlayerData player, String type) {
        switch (type) {
            case "lane_pos":
                return player.lane_pos;
            case "obs":
                return player.obs;
            case "sen":
                return player.sen;
            default:
                throw new RuntimeException("missing pos type " + type);
        }
    }

    private List<Integer> getPlayerIntegerList(PlayerData player, String type) {
        switch (type) {
            case "times":
                return player.times;
            case "gold_t":
                return player.gold_t;
            case "lh_t":
                return player.lh_t;
            case "dn_t":
                return player.dn_t;
            case "xp_t":
                return player.xp_t;
            case "networth_t":
                return player.networth_t;
            case "camps_stacked_t":
                return player.camps_stacked_t;
            case "tower_damage_t":
                return player.tower_damage_t;
            case "hero_damage_t":
                return player.hero_damage_t;
            case "hero_healing_t":
                return player.hero_healing_t;
            default:
                throw new RuntimeException("missing list type " + type);
        }
    }

    private List<Entry> getPlayerEntryList(PlayerData player, String type) {
        switch (type) {
            case "obs_log":
                return player.obs_log;
            case "sen_log":
                return player.sen_log;
            case "obs_left_log":
                return player.obs_left_log;
            case "sen_left_log":
                return player.sen_left_log;
            case "buyback_log":
                return player.buyback_log;
            case "connection_log":
                return player.connection_log;
            default:
                throw new RuntimeException("missing list type " + type);
        }
    }

    private Map<String, Integer> getPlayerMap(PlayerData player, String type) {
        switch (type) {
            case "actions":
                return player.actions;
            case "pings":
                return player.pings;
            case "purchase":
                return player.purchase;
            case "gold_reasons":
                return player.gold_reasons;
            case "xp_reasons":
                return player.xp_reasons;
            case "killed":
                return player.killed;
            case "item_uses":
                return player.item_uses;
            case "ability_uses":
                return player.ability_uses;
            case "damage":
                return player.damage;
            case "damage_taken":
                return player.damage_taken;
            case "damage_inflictor":
                return player.damage_inflictor;
            case "runes":
                return player.runes;
            case "killed_by":
                return player.killed_by;
            case "kill_streaks":
                return player.kill_streaks;
            case "multi_kills":
                return player.multi_kills;
            case "life_state":
                return player.life_state;
            case "healing":
                return player.healing;
            case "damage_inflictor_received":
                return player.damage_inflictor_received;
            case "hero_hits":
                return player.hero_hits;
            default:
                throw new RuntimeException("missing map type " + type);
        }
    }

    public Entry shallowCopy(Entry entry) {
        try {
            return (Entry) entry.clone();
        } catch (CloneNotSupportedException ex) {
            throw new RuntimeException(ex);
        }
    }

    public <T> T deepCopy(T anObject, Class<T> classInfo) {
        // try {
        String text = g.toJson(anObject);
        T newObject = g.fromJson(text, classInfo);
        return newObject;
        // } catch (IllegalArgumentException iex) {
        // System.err.println(iex);
        // GsonBuilder builder = new GsonBuilder();
        // builder.serializeSpecialFloatingPointValues();
        // Gson gson = builder.create();
        // String text = gson.toJson(anObject);
        // System.err.println(text);
        // T newObject = gson.fromJson(text, classInfo);
        // return newObject;
        // }
    }
}

// public UploadProps processUploadProps(List<Entry> entries) {
// UploadProps container = new UploadProps();
// container.playerMap = new HashMap<>();

// for (Entry e : entries) {
// switch (e.type) {
// case "epilogue":
// try {
// JsonNode json = mapper.readTree(e.key);
// JsonNode dota = json.get("gameInfo_").get("dota_");
// container.matchId = dota.get("matchId_").asLong();
// container.gameMode = dota.get("gameMode_").asInt();
// container.radiantWin = dota.get("gameWinner_").asInt() == 2;
// } catch (Exception ex) {
// ex.printStackTrace();
// }
// break;
// case "interval":
// if (!container.playerMap.containsKey(e.playerSlot)) {
// container.playerMap.put(e.playerSlot, new UploadPlayerData());
// }
// UploadPlayerData playerData = container.playerMap.get(e.playerSlot);
// playerData.heroId = e.heroId;
// playerData.level = e.level;
// playerData.kills = e.kills;
// playerData.deaths = e.deaths;
// playerData.assists = e.assists;
// playerData.denies = e.denies;
// playerData.lastHits = e.lh;
// playerData.gold = e.gold;
// playerData.xp = e.xp;
// break;
// }
// }

// return container;
// }