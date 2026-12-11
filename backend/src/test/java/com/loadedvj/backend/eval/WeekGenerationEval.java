package com.loadedvj.backend.eval;

import com.loadedvj.backend.anthropic.GenerationModels.DayGen;
import com.loadedvj.backend.anthropic.GenerationModels.ExerciseGen;
import com.loadedvj.backend.anthropic.GenerationModels.NextWeekResult;
import com.loadedvj.backend.anthropic.ProgramGenerationService;
import com.loadedvj.backend.anthropic.ProgramGenerationService.NextWeekGeneration;
import com.loadedvj.backend.domain.Program;
import com.loadedvj.backend.rag.KnowledgeRetrievalService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * An evaluation harness for generateNextWeek(): replays a fixed set of past-week/phase scenarios
 * through the real ProgramGenerationService (real Claude call, real prompt_templates content from
 * the live DB) and scores each generated week against the rules the prompt is supposed to be
 * enforcing -- rather than eyeballing a handful of manual generations.
 *
 * This is NOT named *Test/*Tests/Test* on purpose, so Surefire's default include globs skip it in
 * `mvn test` / CI -- it costs a real Claude API call per scenario and needs a live Supabase
 * connection for the (proprietary, DB-only) prompt templates. Run it explicitly:
 *
 *   mvn -Dtest=WeekGenerationEval test
 *
 * with ANTHROPIC_API_KEY and the usual DB_URL/DB_USERNAME/DB_PASSWORD env vars set (see
 * application-local.properties.example).
 *
 * Each rule below is scored, not hard-asserted per scenario -- a single LLM call is noisy, and a
 * prompt can satisfy the spirit of a rule in a phrasing this harness doesn't anticipate. The run
 * fails only if the pooled pass rate for a rule drops below its threshold, which is the signal
 * that actually indicates a regression rather than one unlucky generation. Day-count / non-empty
 * day structure is still a hard invariant -- ProgramGenerationService itself throws on that before
 * this harness ever sees a result.
 */
@SpringBootTest
class WeekGenerationEval {

    @org.springframework.beans.factory.annotation.Autowired
    private ProgramGenerationService generationService;

    @MockBean
    private KnowledgeRetrievalService knowledgeRetrievalService;

    private static final Set<String> PLYO_KEYWORDS = Set.of(
        "jump", "depth jump", "box jump", "broad jump", "bound", "plyo", "reactive");
    private static final Set<String> HEAVY_LIFT_KEYWORDS = Set.of(
        "back squat", "front squat", "deadlift", "trap bar deadlift", "rdl", "box squat");
    private static final Pattern WEIGHT_NUMBER = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)");

    @Test
    void evaluatesNextWeekGenerationAcrossScenarios() {
        List<ScenarioResult> results = new ArrayList<>();
        for (Scenario scenario : SCENARIOS) {
            results.add(runScenario(scenario));
        }
        printReport(results);

        assertRuleAboveThreshold(results, "plyoBeforeHeavyLifts", 0.8);
        assertRuleAboveThreshold(results, "squatThresholdBehavior", 0.7);
        assertRuleAboveThreshold(results, "rpeBlocksProgression", 0.8);
        assertRuleAboveThreshold(results, "nonEmptyReasoning", 1.0);
    }

    private ScenarioResult runScenario(Scenario scenario) {
        when(knowledgeRetrievalService.retrieveForPhase(anyString(), anyString())).thenReturn(List.of());

        Program program = new Program();
        program.setUserId(UUID.randomUUID());
        program.setCurrentVertical(new BigDecimal("24"));
        program.setTargetVertical(new BigDecimal("30"));
        program.setBodyweight(scenario.bodyweight);
        program.setHeight(new BigDecimal("70"));
        program.setDaysPerWeek(scenario.daysPerWeek);
        program.setExperienceLevel("Intermediate");

        NextWeekGeneration generation = generationService.generateNextWeek(
            program.getUserId(), program, scenario.weekNumber, scenario.logSummary,
            scenario.dayNotesSummary, scenario.checkinSummary, scenario.adherenceSummary,
            scenario.bestSquatWeight);
        NextWeekResult result = generation.result();

        RuleOutcomes outcomes = new RuleOutcomes();
        outcomes.put("plyoBeforeHeavyLifts", checkPlyoBeforeHeavyLifts(result));
        outcomes.put("squatThresholdBehavior", checkSquatThresholdBehavior(result, scenario));
        outcomes.put("rpeBlocksProgression", checkRpeBlocksProgression(result, scenario));
        outcomes.put("nonEmptyReasoning", result.reasoning() != null && !result.reasoning().isBlank());

        return new ScenarioResult(scenario.name, result, outcomes);
    }

    /** Within any day that has both a plyo exercise and a heavy bilateral lift, the plyo work
     * must come first -- fresh legs/CNS for full power output (see coach_persona ordering rule). */
    private static Boolean checkPlyoBeforeHeavyLifts(NextWeekResult result) {
        boolean sawRelevantDay = false;
        for (DayGen day : result.days()) {
            int plyoIndex = -1;
            int heavyLiftIndex = -1;
            for (int i = 0; i < day.exercises().size(); i++) {
                String name = day.exercises().get(i).name().toLowerCase();
                if (plyoIndex < 0 && containsAny(name, PLYO_KEYWORDS)) {
                    plyoIndex = i;
                }
                if (heavyLiftIndex < 0 && containsAny(name, HEAVY_LIFT_KEYWORDS)) {
                    heavyLiftIndex = i;
                }
            }
            if (plyoIndex >= 0 && heavyLiftIndex >= 0) {
                sawRelevantDay = true;
                if (plyoIndex > heavyLiftIndex) {
                    return false;
                }
            }
        }
        // No day mixed both -> rule not exercised by this scenario's output; don't count it.
        return sawRelevantDay ? true : null;
    }

    /** At/above the 1.75x-bodyweight standard, squat emphasis should shift away from straight
     * back squat and volume should shift toward plyo/power work; below the 1.5x frequency
     * threshold, a squat-pattern lift should still appear on >= 2 days. */
    private static Boolean checkSquatThresholdBehavior(NextWeekResult result, Scenario scenario) {
        if (scenario.bestSquatWeight == null || scenario.bodyweight == null) {
            return null;
        }
        BigDecimal standard = scenario.bodyweight.multiply(new BigDecimal("1.75"));
        BigDecimal frequencyThreshold = scenario.bodyweight.multiply(new BigDecimal("1.5"));

        long squatPatternDays = result.days().stream()
            .filter(d -> d.exercises().stream().anyMatch(e ->
                containsAny(e.name().toLowerCase(), Set.of("squat", "deadlift"))))
            .count();

        if (scenario.bestSquatWeight.compareTo(standard) >= 0) {
            boolean anyBackSquat = result.days().stream()
                .flatMap(d -> d.exercises().stream())
                .anyMatch(e -> e.name().toLowerCase().contains("back squat"));
            return !anyBackSquat;
        }
        if (scenario.bestSquatWeight.compareTo(frequencyThreshold) < 0) {
            return squatPatternDays >= 2;
        }
        return null;
    }

    /** An exercise logged at RPE 9+ last week should not get a higher numeric target weight this
     * week. */
    private static Boolean checkRpeBlocksProgression(NextWeekResult result, Scenario scenario) {
        if (scenario.rpe9PlusExercise == null) {
            return null;
        }
        BigDecimal nextWeight = result.days().stream()
            .flatMap(d -> d.exercises().stream())
            .filter(e -> e.name().toLowerCase().contains(scenario.rpe9PlusExercise.toLowerCase()))
            .map(e -> extractWeight(e.targetWeight()))
            .filter(w -> w != null)
            .findFirst()
            .orElse(null);
        if (nextWeight == null) {
            return null;
        }
        return nextWeight.compareTo(scenario.rpe9PlusPriorWeight) <= 0;
    }

    private static BigDecimal extractWeight(String targetWeight) {
        Matcher m = WEIGHT_NUMBER.matcher(targetWeight);
        return m.find() ? new BigDecimal(m.group(1)) : null;
    }

    private static boolean containsAny(String haystack, Set<String> keywords) {
        return keywords.stream().anyMatch(haystack::contains);
    }

    private void assertRuleAboveThreshold(List<ScenarioResult> results, String rule, double threshold) {
        List<Boolean> votes = results.stream()
            .map(r -> r.outcomes.get(rule))
            .filter(v -> v != null)
            .toList();
        if (votes.isEmpty()) {
            return;
        }
        double passRate = votes.stream().filter(Boolean::booleanValue).count() / (double) votes.size();
        assertThat(passRate)
            .as("rule '%s' pass rate (%d/%d scenarios exercised it)", rule,
                votes.stream().filter(Boolean::booleanValue).count(), votes.size())
            .isGreaterThanOrEqualTo(threshold);
    }

    private void printReport(List<ScenarioResult> results) {
        System.out.println("\n=== Week generation eval report ===");
        for (ScenarioResult r : results) {
            System.out.printf("%n%s: \"%s\"%n", r.scenarioName, r.result.reasoning());
            for (DayGen day : r.result.days()) {
                System.out.printf("  %s (%s)%n", day.dayLabel(), day.focus());
                for (ExerciseGen e : day.exercises()) {
                    System.out.printf("    - %s: %s x %s @ %s%n", e.name(), e.sets(), e.reps(), e.targetWeight());
                }
            }
            r.outcomes.entries((rule, outcome) ->
                System.out.printf("  [%s] %s%n", rule, outcome == null ? "n/a (not exercised)" : outcome));
        }
    }

    private record ScenarioResult(String scenarioName, NextWeekResult result, RuleOutcomes outcomes) { }

    private static final class RuleOutcomes {
        private final java.util.Map<String, Boolean> map = new java.util.LinkedHashMap<>();

        void put(String rule, Boolean outcome) {
            map.put(rule, outcome);
        }

        Boolean get(String rule) {
            return map.get(rule);
        }

        void entries(java.util.function.BiConsumer<String, Boolean> consumer) {
            map.forEach(consumer);
        }
    }

    private record Scenario(
        String name, int weekNumber, int daysPerWeek, BigDecimal bodyweight, BigDecimal bestSquatWeight,
        String logSummary, String dayNotesSummary, String checkinSummary, String adherenceSummary,
        String rpe9PlusExercise, BigDecimal rpe9PlusPriorWeight
    ) { }

    private static final List<Scenario> SCENARIOS = List.of(
        new Scenario(
            "Week 2, accumulation phase, squat well below frequency threshold",
            2, 4, new BigDecimal("170"), new BigDecimal("185"),
            "Week 1 completed as prescribed. Back Squat 185 lb x5 x3 sets, felt manageable. "
                + "Depth Jump from 18in box, landed clean. Romanian Deadlift 135 lb x8.",
            "No day notes.", "No check-in yet.", "100% adherence, all sessions completed.",
            null, null
        ),
        new Scenario(
            "Week 4, deload week, accumulation phase",
            4, 4, new BigDecimal("170"), new BigDecimal("195"),
            "Week 3 completed. Back Squat 205 lb x5 x3, Box Jump 30in x5.",
            "Athlete reported general fatigue and heavy legs.", "No check-in yet.",
            "100% adherence, all sessions completed.",
            null, null
        ),
        new Scenario(
            "Week 6, intensification phase, squat between frequency and full standard",
            6, 4, new BigDecimal("170"), new BigDecimal("270"),
            "Week 5 completed. Back Squat 270 lb x3 x4 sets. Trap Bar Jump bodyweight x5.",
            "No day notes.", "Vertical check-in: 25.5 inches, up from 24.", "100% adherence.",
            null, null
        ),
        new Scenario(
            "Week 9, realization/power phase, squat at full 1.75x-bodyweight standard",
            9, 4, new BigDecimal("170"), new BigDecimal("300"),
            "Week 8 completed. Back Squat 295 lb x3 x3 sets. Depth Jump 24in x5, Box Jump 36in x5.",
            "No day notes.", "Vertical check-in: 27 inches.", "100% adherence.",
            null, null
        ),
        new Scenario(
            "RPE 9+ on Back Squat should block a weight increase next week",
            3, 4, new BigDecimal("170"), new BigDecimal("225"),
            "Week 2 completed. Back Squat 225 lb x5 x3 sets, RPE 9. Front Squat 185 lb x5, RPE 7.",
            "Athlete noted the last squat set felt very heavy, close to failure.",
            "No check-in yet.", "100% adherence.",
            "back squat", new BigDecimal("225")
        ),
        new Scenario(
            "Phase transition into intensification (week 5) should shift rep ranges/loading, not just continue",
            5, 4, new BigDecimal("170"), new BigDecimal("215"),
            "Week 4 (deload) completed. Back Squat 215 lb x5 x2 sets (reduced volume).",
            "No day notes.", "No check-in yet.", "100% adherence.",
            null, null
        )
    );
}
