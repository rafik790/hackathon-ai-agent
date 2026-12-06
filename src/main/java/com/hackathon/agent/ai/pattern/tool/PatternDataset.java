package com.hackathon.agent.ai.pattern.tool;

import com.hackathon.agent.ai.pattern.data.FailureGrouping.Group;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport.Statistics;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The failure history of one pattern analysis as the backend computed it: the statistics of the requested period and
 * scope and its failure groups. The agent's tools read only this snapshot, which travels to them in Spring AI's
 * {@code ToolContext} under {@link #KEY}; they cannot widen the period or scope, and every figure they return comes
 * from it. It also records which groups the agent has seen, since its report may only cite those.
 *
 * @param groups       the groups the agent can see, the largest first (at most {@code agent.patterns.max-groups})
 * @param hiddenGroups smaller groups left out of the snapshot
 * @param missing      data sources that could not be read
 */
public record PatternDataset(Statistics statistics, List<Group> groups, int hiddenGroups, List<String> missing,
                             Set<String> seen) {

    /** Key of the dataset in the {@code ToolContext}. */
    public static final String KEY = "pattern.dataset";

    public PatternDataset(Statistics statistics, List<Group> groups, int hiddenGroups, List<String> missing) {
        // Written by the tool's thread, read by the agent's.
        this(statistics, List.copyOf(groups), hiddenGroups, List.copyOf(missing), ConcurrentHashMap.newKeySet());
    }

    public Optional<Group> group(String id) {
        return groups.stream().filter(g -> g.id().equalsIgnoreCase(id)).findFirst();
    }

    /** Marks groups as seen by the agent: a tool result showed them. */
    public void saw(List<Group> shown) {
        shown.forEach(g -> seen.add(g.id()));
    }

    /** Groups by id, in the order of {@link #groups}. */
    public Map<String, Group> byId() {
        Map<String, Group> byId = new LinkedHashMap<>();
        groups.forEach(g -> byId.put(g.id(), g));
        return byId;
    }
}
