# Word Filter + Word Match Optimisation: Copilot Implementation Guide

**Scope:** Oracle pass 4 (Word Filter) and pass 5 (Word Match) in the Java + Elasticsearch screening engine, plus the route label caps behind AMLS-1271.
**Code:** `WordRoutes.java` (one file) and `WordRoutesTest.java` (JUnit 5).
**Status:** compiled and tested on this side (results in section 9). The parts that use the ES client and your Spring classes (sections 6–8) are written to your existing signatures but were **not compiled here**, so Copilot must compile and test them in your project.

This guide replaces `WORD_FILTER_GATE_V3_COPILOT_GUIDE.md`, `WORD_FILTER_GATE_V4_GUIDE.md` and the `word-blocks-optimization` README. Everything needed is in this file and the two Java files.

---

## 1. What this delivers

| Area | Before | After |
|---|---|---|
| Word Filter scoring (Java) | Jaro-Winkler + full Levenshtein for every customer word order, twice: up to 2.5 ms per candidate | Length and letter checks first, banded Levenshtein, JW only for passing names: **0.5–1.5 µs per candidate**, same output |
| WORD_FILTER candidates from ES | Every list name sharing one significant word (millions per day) | Only names that can still pass the edit threshold: **7.8% at FR 70, 0.95% at FR 80, 0.30% at FR 85**, 0 missed |
| Word Match | Scored on WORD_FILTER candidates | Own WORD_MATCH route with a word-count / initials key: **0.5% of today's candidates**, 0 missed |
| Label caps | A cap hit fails the screening (AMLS-1271: FUZZY 5,000 < 5,467) | Caps sized per route, total checked against `search.max_buckets` at start-up |

Alerts do not change. Both prefilters are proven zero-miss (section 3), and the scoring returns the same customer order, JW, EDS and exact flag as the previous blocks.

---

## 2. How it works (plain words)

### 2.1 Word Filter scoring

Word Filter alerts when **one word order** of the cleaned customer has edit similarity ≥ FR_WORD_MATCHES with the cleaned list name, and the best JW ≥ JARO_FILTER. Every word order has the **same length and the same letters**. So before comparing any order:

1. **Length check:** if the lengths differ by more than k, no order can pass. Stop.
2. **Letter check:** if fewer than (longer − k) letters are shared, no order can pass. Stop.
3. **Levenshtein limited to k:** compute only a band of width 2k+1, and stop as soon as a whole row is above k.
4. **Jaro-Winkler:** only for names that passed the edit threshold.

k is the largest edit distance whose rounded similarity is still ≥ the threshold, using exactly the engine formula `round2((1 − d / longer) × 100)`.

*Example:* the customer is `MOHAMMEDALI` (11 letters) at FR 80, so k = 2. A list name of 15 letters is dropped by step 1 without any Levenshtein.

### 2.2 WORD_FILTER gate (ES prefilter)

The same two checks, done inside ES. The problem is that the cleaned list name depends on the screening entity's noise list, which the index does not know.

**The trick:** a word that is noise in *any* entity list is "removable". The index stores the letters of **every form** of the name, meaning the name with any subset of its removable words taken out. Whatever list is active, the real cleaned name is one of those forms.

*Example:* `MOHAMMED AL ALI`, where AL is noise in some list. The forms are `MOHAMMEDALALI` (13) and `MOHAMMEDALI` (11). The stored tokens are `B13_M_1 B13_O_1 … B11_M_1 … B11_I_1`: length bucket, letter, and which occurrence of that letter.

The query sends one clause per possible length, asking for the number of letters that length needs. A customer `MOHAMMEDALI` at FR 80 gives:

| Length | Letters needed |
|---|---|
| 9, 10, 11 | 9 |
| 12 | 10 |
| 13 | 11 |

Three cases always pass:

- a name whose kept word has become noise since it was indexed;
- a name that is not gated (not re-synced yet, or more than 8 removable words);
- every name, when FR is 0.

### 2.3 WORD_MATCH key (ES prefilter)

Word Match needs every customer word paired with its own list word that has the same first letter (exact, prefix or initial). Word counts must also fit: 1 customer word allows 1–2 list words; otherwise the counts must be equal. So:

- **1-word customer:** `wordCount` between 1 and 2.
- **2+ words:** `wordInitials` (sorted first letters) must be equal. For example, "JOHN SMITH" and "SMITH J" both give `JS`.

### 2.4 Label caps (AMLS-1271)

Each route returns its matching names as aggregation labels, up to a cap. If ES reports more names than the cap (`sum_other_doc_count > 0`), the engine throws `IncompleteCandidateSearchException` rather than miss names. **That guard is correct and stays.** The fix is to size the caps. In AMLS-1271, FUZZY found 5,467 names against a cap of 5,000.

---

## 3. Why nothing can be missed

**Gate:**

1. If the active list makes a word noise that was not removable at index time, `wfKeptWords` contains that word, and the query passes the name.
2. Otherwise, every active noise word in the name was removable. So the active cleaning is one of the stored forms.
3. A real alert means that form has a length within k of the customer and shares at least (longer − k) letters. The clause for its length bucket asks for no more than that, so it matches.
4. Names that are not gated always pass (`must_not wfGated:true`).

**WORD_MATCH key:** each matched pair has equal first letters and the word-count rule is part of the block. So an alert implies equal sorted initials (2+ words) or a word count of 1–2 (1 word).

---

## 4. Rules that must hold (put them in code review)

1. **Same threshold:** the gate is planned with the SAME `FR_WORD_MATCHES` value Word Filter is scored with.
2. **Same customer:** the gate customer is the SAME compact string Word Filter permutes: `wordFilterCustomer.gateCustomer()`.
3. **Same noise list:** the `wfKeptWords` clause uses the SAME prepared noise list Word Filter uses for this screening: `wordFilterCustomer.preparedNoiseWords()`.
4. **Union of all lists:** the sync job builds the gate fields with the UNION of ALL entities' active noise words, not one entity's list.
5. **Same name string:** the name passed to the sync helpers is exactly the string the engine later decodes as `matchedName`. That is the same `name` passed to `NameLabel.name(...)`.
6. **Same file version:** the sync job and the engine run the SAME `WordRoutes.java`, with the same `Gate.TOKEN_FORMAT_VERSION`.
7. **Gate needs the WORD_MATCH route:** never enable the gate unless the WORD_MATCH route is enabled. Otherwise Word Match loses candidates. Start-up must fail if this is violated (section 7.1).
8. **Never disable the label truncation guard.**

---

## 5. Index mapping (ES 8.19)

Add these fields to `searchableNames.properties` in the index template **and** apply them to the live index. Adding new fields is allowed without reindexing.

```json
PUT /<index>/_mapping
{
  "properties": {
    "searchableNames": {
      "type": "nested",
      "properties": {
        "wfLetterTokens": { "type": "text", "index_options": "docs", "norms": false, "analyzer": "percentage_token_analyzer" },
        "wfKeptWords":    { "type": "keyword" },
        "wfGated":        { "type": "boolean" },
        "wordCount":      { "type": "short" },
        "wordInitials":   { "type": "keyword" }
      }
    }
  }
}
```

- `percentage_token_analyzer` is whitespace + uppercase. The tokens are already upper case, including the hex digits.
- **Optional, only at the next index creation:** `"_source": { "excludes": ["searchableNames.wfLetterTokens"] }`. Nothing reads these tokens back, and `_source` settings cannot be changed on an existing index.
- Records that are not re-synced simply lack the fields, and both routes let them through. This makes deployment order safe.

---

## 6. Sync job (`com.aml.batch.screeningsync`)

### 6.1 Dependencies and file

- Copy `WordRoutes.java` unchanged into the sync project, in the same package `com.aml.screeningengine.wordroutes`. Better still, put it in a shared module that both projects depend on.
- Add `org.apache.commons:commons-text`, the same version as the engine, if the sync project does not already have it.

### 6.2 `SearchableName` (Lombok model)

```java
// add at the end of model/SearchableName.java (keep @Data @Builder @NoArgsConstructor @AllArgsConstructor)
private List<String> wfLetterTokens;   // null when not gated
private List<String> wfKeptWords;
private Boolean wfGated;
private Integer wordCount;
private String wordInitials;
```

### 6.3 Union noise list: once per batch, never per record

```sql
SELECT DISTINCT NOISE_WORD_NAME
FROM   <noise word master table>                -- the table the engine reads noise words from
WHERE  ACTIVE_IND = 'Y' AND APPROVAL_STATUS = 'A'
-- NO entity filter: the union of ALL entities
```

```java
// ScreeningSyncService (or wherever a batch starts): read once per batch
Set<String> preparedUnionNoise = WordRoutes.Text.prepareNoiseWords(noiseWordRepository.findAllActiveNoiseWords());
```

Pass `preparedUnionNoise` down to the processor, as a method argument or a batch-scoped field. It is read-only, so it is thread-safe.

### 6.4 `ScreeningRepositoryProcessor.buildSearchableName(...)`

```java
private SearchableName buildSearchableName(String name, String matchedNameField, boolean english,
                                           Set<String> preparedUnionNoise) {
    // ... existing code that builds compactName, soundexCodes, tokens ...
    SearchableName.SearchableNameBuilder builder = SearchableName.builder()
            .name(name)
            .matchedNameField(matchedNameField);
            // ... existing setters unchanged ...

    if (english) {                                   // Word Filter / Word Match are Latin-only routes
        WordRoutes.Gate.IndexFields gate = WordRoutes.Gate.indexFields(name, preparedUnionNoise);
        builder.wfLetterTokens(gate.gated() ? gate.letterTokens() : null)
               .wfKeptWords(gate.keptWords())
               .wfGated(gate.gated())
               .wordCount(WordRoutes.WordMatch.wordCount(name))
               .wordInitials(WordRoutes.WordMatch.initialsKey(name));
    }
    return builder.build();
}
```

- `name` must be the same variable that goes into `NameLabel.name(nameKey, matchedNameField, name, compactName)` (rule 5).
- Any code that copies a `SearchableName` (for example `assignSearchableNameIdentity`) must copy the five new fields. **Don't drop them.**
- **Back-fill:** run a full re-sync once after deployment. Until then, unsynced records pass through both routes.

### 6.5 Noise list changes

No job is needed for correctness. A name containing a newly added noise word passes the gate through `wfKeptWords` until its record is re-synced normally. A periodic full re-sync, such as a weekly run, refreshes the forms and keeps the gate tight.

---

## 7. Screening engine

### 7.1 Properties (`ScreeningEngineProperties`)

```yaml
aml:
  screening:
    engine:
      word-match-route-enabled: false     # step 1 of rollout
      word-filter-gate-enabled: false     # step 2, only after word-match-route-enabled
      search-max-buckets: 65536           # must equal the cluster setting search.max_buckets
      label-caps:                         # see 7.5; list EVERY route of the request
        FUZZY: 20000                      # AMLS-1271
        WORD_MATCH: 10000                 # new route
        # WORD_FILTER, SOUNDEX, PERCENTAGE, FUZZY_PATTERN, WORD_FUZZY ...: keep today's values
```

Keep today's WORD_FILTER cap until the gate is on and measured. Lowering it while the gate is off causes cap hits.

Add the fields with getters, and a fail-fast start-up check:

```java
@PostConstruct
void validateWordRoutes() {
    if (wordFilterGateEnabled && !wordMatchRouteEnabled) {
        throw new IllegalStateException(
                "aml.screening.engine.word-filter-gate-enabled requires word-match-route-enabled (Word Match would lose candidates)");
    }
    WordRoutes.LabelCaps.validate(labelCaps, searchMaxBuckets, 0);
}
```

Pass every route cap that can appear in one request to `labelCaps`. If other aggregations add buckets, pass their total as the third argument.

**Before deploying,** add up today's caps plus the new ones. If the total is above `search-max-buckets`, the application will refuse to start, which is intended. Fix the caps first (7.5).

### 7.2 Query factory (`BlacklistCandidateQueryFactory`)

```java
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import com.aml.screeningengine.wordroutes.WordRoutes;
import java.io.StringReader;

private static final WordRoutes.EsRoutes.FieldNames WORD_ROUTE_FIELDS =
        WordRoutes.EsRoutes.FieldNames.of(SEARCHABLE_NAMES_PATH);   // name field must equal NAME_FIELD (check!)

/** Inputs for the two word routes; built once per screening in the service. */
public record WordRoutesInput(
        List<WordRoutes.Gate.BucketClause> wordFilterGate,      // empty = send WORD_FILTER ungated
        Set<String> preparedActiveNoiseWords,                   // wordFilterCustomer.preparedNoiseWords()
        WordRoutes.WordMatch.Prepared wordMatchCustomer,
        boolean wordMatchRouteEnabled) {
}

// in createSearchableNameRoutes(...): replace the WORD_FILTER route
if (!input.significantWords().isEmpty()) {
    WordRoutesInput w = input.wordRoutes();
    routes.put(CandidateRoute.WORD_FILTER, createEnglishRoute(CandidateRoute.WORD_FILTER, json(
            WordRoutes.EsRoutes.wordFilterRoute(input.significantWords(), w.wordFilterGate(),
                    w.preparedActiveNoiseWords(), WORD_ROUTE_FIELDS))));
    if (w.wordMatchRouteEnabled() && w.wordMatchCustomer().wordCount() > 0) {
        routes.put(CandidateRoute.WORD_MATCH, createEnglishRoute(CandidateRoute.WORD_MATCH, json(
                WordRoutes.EsRoutes.wordMatchRoute(input.significantWords(), w.wordMatchCustomer(), WORD_ROUTE_FIELDS))));
    }
}

private static Query json(String json) {
    return Query.of(q -> q.withJson(new StringReader(json)));
}
```

- `createEnglishRoute` stays as it is: it adds the `matchedNameField` filter and `_name`.
- If `NAME_FIELD` is not `SEARCHABLE_NAMES_PATH + ".name"`, build `new WordRoutes.EsRoutes.FieldNames(NAME_FIELD, …)` explicitly.
- Add `WORD_MATCH` to `CandidateRoute` if it is not already a searchable route, and to the label aggregation. Routes are read back from the aggregation names, so the repository needs no other change.
- Clause budget: the gate sends about 250 tokens on average, at most about 850 at FR 70. This is far below `indices.query.bool.max_clause_count` (4,096).

### 7.3 Service (`ScreeningEngineService.screen(...)`)

```java
// once per screening
WordRoutes.WordFilter.Prepared wordFilterCustomer = compactPermutations.isEmpty()
        ? null : WordRoutes.WordFilter.prepare(compactPermutations, noiseWords);
WordRoutes.WordMatch.Prepared wordMatchCustomer = WordRoutes.WordMatch.prepare(normalizedName);
double frWordMatches = thresholdProperties.getWordFilterEditDistance();

List<WordRoutes.Gate.BucketClause> gate =
        engineProperties.isWordFilterGateEnabled() && wordFilterCustomer != null && !significantWords.isEmpty()
                ? WordRoutes.Gate.plan(wordFilterCustomer.gateCustomer(), frWordMatches)       // rules 1 + 2
                : List.of();
var wordRoutes = new BlacklistCandidateQueryFactory.WordRoutesInput(
        gate,
        wordFilterCustomer == null ? Set.of() : wordFilterCustomer.preparedNoiseWords(),     // rule 3
        wordMatchCustomer,
        engineProperties.isWordMatchRouteEnabled());
// pass wordRoutes into createSearch(...)

// scoring
List<ScreeningCandidate> wordFilterCandidates =
        CandidateRouteDistributor.candidatesFor(candidatesByRoute, CandidateRoute.WORD_FILTER);
if (wordFilterCustomer != null) {
    for (ScreeningCandidate candidate : wordFilterCandidates) {
        wordFilterBlock.evaluate(candidate, wordFilterCustomer, thresholdProperties.getJaroFilter(), frWordMatches)
                .ifPresent(results::add);
    }
}
List<ScreeningCandidate> wordMatchCandidates = engineProperties.isWordMatchRouteEnabled()
        ? CandidateRouteDistributor.candidatesFor(candidatesByRoute, CandidateRoute.WORD_MATCH)
        : wordFilterCandidates;                                  // flag off: exactly today's behaviour
for (ScreeningCandidate candidate : wordMatchCandidates) {
    wordMatchBlock.evaluate(candidate, wordMatchCustomer).ifPresent(results::add);
}
```

### 7.4 Blocks become thin adapters

Keep the class names, packages and Spring annotations, and replace the bodies:

```java
public final class WordFilterBlock {
    private static final Set<MatchType> ELIGIBLE = EnumSet.of(MatchType.LATIN_NAME, MatchType.AKA_NAME_ENG, MatchType.FKA_NAME_ENG);

    public Optional<MatchResult> evaluate(ScreeningCandidate candidate, WordRoutes.WordFilter.Prepared customer,
                                          double jaroThreshold, double editThreshold) {
        if (candidate == null) {
            throw new IllegalArgumentException("candidate must not be null");
        }
        if (!candidate.hasRoute(CandidateRoute.WORD_FILTER) || !ELIGIBLE.contains(candidate.matchedNameType())) {
            return Optional.empty();
        }
        return WordRoutes.WordFilter.score(customer, candidate.matchedName(), jaroThreshold, editThreshold)
                .map(score -> MatchResult.fromCandidate(candidate, CandidateRoute.WORD_FILTER,
                        score.customerOrder(), score.editSimilarity(), score.jaroWinkler(), score.editSimilarity(),
                        jaroThreshold, editThreshold, score.exact()));
    }
}

public final class WordMatchBlock {
    private static final String PEP_GO_CODE = "508";
    private static final Set<MatchType> ELIGIBLE = EnumSet.of(MatchType.LATIN_NAME, MatchType.AKA_NAME_ENG, MatchType.FKA_NAME_ENG);

    public Optional<MatchResult> evaluate(ScreeningCandidate candidate, WordRoutes.WordMatch.Prepared customer) {
        if (candidate == null) {
            throw new IllegalArgumentException("candidate must not be null");
        }
        if (PEP_GO_CODE.equals(candidate.goCode()) || !ELIGIBLE.contains(candidate.matchedNameType())
                || !WordRoutes.WordMatch.matches(customer, candidate.matchedName())) {
            return Optional.empty();
        }
        return Optional.of(MatchResult.fromCandidate(candidate, CandidateRoute.WORD_MATCH,
                customer.normalizedCustomerName(), 0.0, 0.0, 0.0, 0.0, 0.0, false));
    }
}
```

The old `WordFilterBlock` / `WordMatchBlock` internals and the helper methods added in earlier zips (`prepareNoiseWords`, `compactWithoutPreparedNoiseWords`, `editSimilarityFromDistance`, `levenshteinWithin`, `WordFilterGate`) can then be deleted. **Delete them only after** the equivalence test passes in your build.

### 7.5 Label caps and AMLS-1271

1. **Immediate fix:** set the FUZZY cap to 20,000, then re-run transaction 13010230468177.
2. **Size every route from data, not guesses.** On dev, log the label count per route per screening, using route name and count only, never names. Set each cap to about 2× the largest count seen, rounded up.
   - With the gate on, WORD_FILTER needs far less. The real-name test peaked around 800 at FR 70 (p99).
3. **Check the total.** Every route cap that can be in one request must add up to no more than `search.max_buckets`. `LabelCaps.validate` enforces this at start-up.
   - If the total doesn't fit, lower the caps of routes that never come close, or ask Ops to raise the cluster setting (`PUT _cluster/settings {"persistent":{"search.max_buckets": N}}`) and set the same N in `search-max-buckets`.
4. **Monitor:** count `IncompleteCandidateSearchException` per route. It should be zero. Any hit means a cap is too low. It is never a reason to remove the guard.
5. **Related, separate change (verify first):** Oracle runs the non-PEP FUZZY query only when the fuzzy exception is N (2+ significant words). If the engine sends the FUZZY route for 1-word names, skipping it is Oracle parity and removes the heaviest FUZZY cases.

---

## 8. Security, PII and operations standards

- No method in `WordRoutes` logs, and no exception message contains a customer or list name. Keep it that way in the adapters, the factory and the service. Log route names, counts, durations and IDs only.
- `wfLetterTokens`, `wfKeptWords` and `wordInitials` are derived from personal data. They follow the same index access controls as `name`.
- All classes are stateless. `Prepared` objects are immutable and safe to share across threads.
- Inputs are validated: thresholds must be 0–100, and blank customers are rejected with `IllegalArgumentException`. A list name made only of `-` / `,` returns no match. It used to abort the whole screening.
- Feature flags give a rollback with no reindex: turn both flags off.

---

## 9. Tests

### 9.1 Unit tests (`WordRoutesTest.java`, JUnit 5, no Spring/ES)

| Test | Checks |
|---|---|
| `levenshteinWithinEqualsFullDistanceWhenWithinLimit` | 200,000 random pairs, banded vs full |
| `splitEqualsTheRegexSplit` | 200,000 strings with tabs, VT, FF, CR, NBSP, `-`, `,` |
| `wordFilterGivesExactlyTheLegacyResult` | new vs previous Word Filter: same order, EDS, JW, exact flag. 10 FR × 4 JW thresholds, including 0, 77.78 and 100 |
| `wordMatchGivesExactlyTheLegacyResult` | 60,000 customer/list pairs |
| `wordMatchKeysNeverDropAnAlert` | 300,000 pairs: every alert passes the key |
| `gateNeverDropsAWordFilterAlert` | random union/active lists, including words added after indexing: every alert passes the gate |
| `gateBucketsAndPlanAreStable` | the guide example plan, buckets and a golden index example (token format v1) |
| `routeJsonIsValidAndCarriesEveryClause` | strict JSON validity, every clause present, escaping |
| `labelCapsAreValidatedAgainstMaxBuckets` | the cap total vs `max_buckets` |

**Results here:** 11 of 11 pass in about 4 s. Eight deliberately planted bugs were each caught:

- letter requirement +1
- tie rule
- k − 1
- unsorted initials
- missing VT in the split
- storing only the raw and fully cleaned forms
- bucket shift
- broken JSON escaping

Run: `mvn -Dtest=WordRoutesTest test`

### 9.2 Real-name check done here

262,693 OpenSanctions names, 50 synthetic entity noise lists (10 edited after indexing), about 1,400 screenings.

| FR | WORD_FILTER candidates kept by the gate | p99 per screening | Alerts | Missed |
|---|---|---|---|---|
| 70 | 7.78% | 801 | 9,729 | **0** |
| 80 | 0.95% | 91 | 2,648 | **0** |
| 85 | 0.30% | 25 | 1,996 | **0** |

- The WORD_MATCH key keeps 0.50% of today's candidates: 1,183 alerts, **0 missed**.
- Index build: 2.5 s for 262k names, 32 tokens per name. That is about 2 min single-threaded for 11M names.
- Word Filter scoring speed:

| Customer | Word orders | New | Old |
|---|---|---|---|
| OOO SZRTS KONTSERNA PVO ALMAZ ANTEI | 720 | 1.5 µs | ~2,500 µs |
| MOHAMMAD AHMAD HASSAN | 6 | 0.55 µs | 16 µs |

### 9.3 On dev (small first, then ask before large)

1. Deploy the mapping. Deploy the sync and run a full re-sync. Deploy the engine with both flags **off**. Alerts must equal today's.
2. Turn on `word-match-route-enabled`. Screen 20 tricky customers with the flag off and on. **Word Match alerts must be identical.**
3. Turn on `word-filter-gate-enabled`. Screen the same 20. **All alerts must be identical.** Record WORD_FILTER / WORD_MATCH label counts and ES `took`.
4. Only then move to large sets and p99. Target: ES `took` p99 ≤ 250 ms warm, and zero `IncompleteCandidateSearchException`.

**Rollback:** turn both flags off. The new index fields are ignored.

---

## 10. Known limits

- **Names with more than 8 removable words** are stored ungated, so they always pass. That was 1 name in 262k.
- **The 508 (PEP) Word Filter branch** is not built yet. When it is, call `Gate.plan` with the raw compact customer and leave out the kept-words clause; the stored forms already include the raw name.
- **Different noise lists in one screening:** if Word Filter ever uses another noise list than the one in `preparedNoiseWords()`, rule 3 breaks. Pass the same object.

---

## 11. Copilot prompts (run in order, compile and test after each)

1. "Add `WordRoutes.java` to the engine at `com/aml/screeningengine/wordroutes/` and `WordRoutesTest.java` under test. Run `mvn -Dtest=WordRoutesTest test` and make sure all 11 pass. Do not change `WordRoutes.java`."
2. "Add the five mapping fields from guide section 5 to the index template JSON and prepare the `PUT _mapping` request."
3. "In the sync project, add `WordRoutes.java` unchanged (same package) and commons-text if missing. Add the five fields to `SearchableName` (guide 6.2). Load the union noise list once per batch (6.3), and set the fields in `buildSearchableName` for English names (6.4). Make sure every copy of `SearchableName` keeps the five fields."
4. "Add `word-match-route-enabled`, `word-filter-gate-enabled`, `search-max-buckets` and `label-caps` to `ScreeningEngineProperties`, with the start-up validation from guide 7.1."
5. "In `BlacklistCandidateQueryFactory`, add `WordRoutesInput`, the `json(...)` helper, and the WORD_FILTER / WORD_MATCH routes exactly as in guide 7.2. Keep `createEnglishRoute`. Verify `NAME_FIELD` equals `SEARCHABLE_NAMES_PATH + \".name\"`."
6. "In `ScreeningEngineService`, apply guide 7.3. Replace the bodies of `WordFilterBlock` and `WordMatchBlock` with the adapters in 7.4, keeping their packages and annotations."
7. "Set the label caps from guide 7.5 and add a per-route metric counting `IncompleteCandidateSearchException` (route name only, no names)."
8. "Write an integration test on dev data: 20 tricky customers screened with the flags off and on must give identical alerts (guide 9.3)."
