# Exact Oracle Soundex Route: Copilot Implementation Guide

**Scope:** the Soundex pass of `AML_SCAN_CIP_MSTR_PKG.AML_SP_CIP_FULL_SCAN` in the Java + Elasticsearch engine.
**Files:** `SoundexKeys.java` (index keys; sync job AND engine, JDK only), `OracleSoundexRoute.java` (query and result; engine only), `WordOrderSearch.java` (compares one list name with all word orders; engine only), `FastSimilarity.java` (Jaro-Winkler and edit distance for ALL blocks; engine only), `SoundexBlock.java` (replaces the current one), `OracleSoundexRouteTest.java` (JUnit 5), `oracle_soundex_proof.sql` (read-only proof for UAT).
**Changed on 23 Dec (evening):** the one large class is split, and comparing a name creates no objects any more. Index keys, query and scores are unchanged, so no new re-sync is needed.
**Status:** `SoundexKeys`, `OracleSoundexRoute`, `WordOrderSearch`, `FastSimilarity` and the tests were compiled and run here. `SoundexBlock` was compiled against stand-ins of your model classes. The code in sections 5 and 6 uses your classes and the ES client and was **not compiled here**: Copilot must compile and test it in your project.

---

## 1. Result

| | Today's Java route | New route |
|---|---|---|
| Legacy hits found, PEP (508, threshold 60) | 2–6% | **100%** |
| Legacy hits found, general (507, thresholds 70/75/80) | 33–47% | **100%** |
| Extra alerts compared with legacy | 0–1% | **0** |
| Score equals legacy MATCH_PERCENT | not always (2 decimals) | **always** |

"Legacy" here is the package logic written out literally in Java, with Oracle functions checked against real Oracle output. `oracle_soundex_proof.sql` is the last step: it proves the same on your own database (section 8).

The percentages for today's route are for the Soundex route alone. Other routes find some of the same names.

---

## 2. The legacy rule

The customer name keeps its noise words. A hyphen becomes a space.

**Up to 10 words** (counted BEFORE the hyphens are split; limit = AML_SCANNING_FACTOR_LIMT). A list name alerts if ONE word order of the customer meets all three:

1. the same 3 Soundex digits as the list name (the first letter is ignored);
2. Jaro-Winkler ≥ AML_JARO_FILTER_PERCENTAGE (80);
3. edit similarity ≥ the category threshold.

GO codes: 508 with the PEP threshold; 507, 666 and 1 with the general threshold. Nothing else, so 512 is not screened.

**More than 10 words:** only the original order, and the FULL code (letter + digits) must be equal. GO codes: 508 (PEP); 507, 1, 666, 971, 91, 111, 900, 105, 999 (general).

*Example:* customer `NOHAMMED ALI`, list name `MOHAMMED ALI`. Codes N534 and M534: same digits. Jaro-Winkler 88, edit similarity 92. Alert with 92%.

### Why today's route misses

| Today | Legacy | Effect |
|---|---|---|
| Every customer word's code, with its first letter, must exist in the list name | Digits of the whole name only | Main cause: `NOHAMMED` never finds `MOHAMMED`, one extra customer word finds nothing |
| Noise words removed first | Kept | Different codes and scores |
| Commons Soundex | H and W separate equal digits: ASHCROFT = A226 | Different codes |
| Edit similarity with 2 decimals | Rounded UP to an integer: 69.23 → 70 | Borderline misses |
| Commons Jaro-Winkler: prefix bonus only above 0.7 | Bonus always, bytes instead of characters, truncated | Borderline misses |
| Orders for at most 5 words | At most 10 | Misses for 6–10 words |

---

## 3. How the new route works

### 3.1 Elasticsearch: two fields per name

For `ALI` of GO code 508:

```
sxKeys  : 508.400.3   508.A400.3                    GO code . Soundex code . length in bytes
sxParts : A.1 L.1 I.1   _.A.1 A.L.1 L.I.1 I._.1      characters, then neighbouring pairs
```

The query asks for three things:

1. **Key:** right GO code, right digits, possible length. One dictionary lookup; about 97% of the names are never touched.
2. **Characters in common:** at least L − k.
3. **Pairs in common:** at least L + 1 − 2k.

L is the longer of the two lengths and k the edits allowed at that length.

**Why nothing can be lost.** Changing one character removes at most 1 character and at most 2 pairs. With a space at both ends, every word order has the *same* pairs (`ALI KHAN` and `KHAN ALI`), so one query covers all orders. A name that shares less than this needs more than k edits, and Oracle would reject it too.

For names whose first letter fits no customer word order there is a stricter character count, because Jaro-Winkler then has no prefix bonus.

*Example:* `NOHAMMED ALI` at 75% against names of 9 to 14 bytes needs at least 9 of its 12 characters and 7 of its 13 pairs.

### 3.2 Java: the exact decision

Java builds the customer's word orders word by word and drops a beginning as soon as its digits differ or its edits are already too many. A 10-word name does not need 3.6 million orders.

The result is the best order, with Oracle's own integer scores.

---

## 4. Index mapping

Add to `searchableNames.properties` (existing index: `PUT /<index>/_mapping`; also add it to the index template):

```json
{
  "properties": {
    "searchableNames": {
      "type": "nested",
      "properties": {
        "sxKeys":  { "type": "keyword", "doc_values": false, "norms": false },
        "sxParts": { "type": "text", "index_options": "docs", "norms": false, "analyzer": "percentage_token_analyzer" }
      }
    }
  }
}
```

- `percentage_token_analyzer` is your existing whitespace analyzer. It must not split on `.` or `_`.
- Size measured in Lucene: 0.68 GB for 11 million names, including the name itself. `_source` adds more. At the next index creation you can exclude `searchableNames.sxKeys` and `searchableNames.sxParts` from `_source`, but only if the sync always writes whole documents: a partial update or `_reindex` would lose excluded fields.
- `soundexCodes` can be removed later, after the old route is gone.

---

## 5. Sync job

**5.1** Copy `SoundexKeys.java` into the sync project unchanged (or share it as a small jar). Both sides must have the same `KEY_FORMAT_VERSION`.

**5.2** `SearchableName`: add

```java
private List<String> sxKeys;    // null for Arabic names
private String sxParts;         // null for Arabic names
private List<String> spellings; // Oracle spellings (hyphens kept); not indexed
```

Mark `spellings` with `@JsonIgnore`.

**5.3** `ScreeningRepositoryProcessor.addNames`: today `AL-SAUD` and `AL SAUD` become one entry and the hyphen is lost. Oracle compares each spelling, so keep them:

```java
for (String part : rawNames.split(";")) {
    String trimmed = part.trim();
    if (trimmed.isBlank()) {
        continue;
    }
    String name = english ? normalizeEnglishName(trimmed) : normalizeArabicName(trimmed);
    SearchableName entry = uniqueNames.computeIfAbsent(name, n -> buildSearchableName(n, matchedNameField, english));
    if (english) {
        if (entry.getSpellings() == null) {
            entry.setSpellings(new ArrayList<>());
        }
        entry.getSpellings().add(SoundexKeys.listName(trimmed));
    }
}
```

**5.4** After all names of the record are collected, once per Latin entry:

```java
SoundexKeys.IndexFields sx = SoundexKeys.indexFields(source.goCode(), entry.getSpellings());
entry.setSxKeys(sx.keys());
entry.setSxParts(String.join(" ", sx.parts()));
```

**5.5** Label: add the spellings as an optional 4th value. It is empty for about 95% of the names.

```java
String spellings = name.getSpellings() == null ? ""
        : SoundexKeys.spellingsToLabel(name.getSpellings(), name.getName());
String nameRef = spellings.isEmpty()
        ? NameLabel.encode(nameKey, name.getMatchedNameField(), name.getName(), name.getCompactName())
        : NameLabel.encode(nameKey, name.getMatchedNameField(), name.getName(), name.getCompactName(), spellings);
validateReference(nameRef, nameKey, spellings.isEmpty() ? 3 : 4);
```

`NameLabel.decode` already accepts more values; `value(3)` returns `""` when it is absent.

**5.6** Run a full re-sync. Names without any letter A–Z get `sxKeys: ["NONE"]`, so afterwards every Latin entry has the field.

---

## 6. Engine

**6.1 Properties** (`ScreeningEngineProperties`, `application.yml`):

```yaml
aml.screening.engine:
  exact-soundex-enabled: false       # section 7
  soundex-permutation-word-limit: 10 # AML_SCANNING_FACTOR_LIMT
```

**6.2 Thresholds**, once at start-up:

```java
new OracleSoundexRoute.Thresholds(
        3, 8, 15,                                                    // AML_CATEGORY_1/2/3_LENGTH
        t.getEditDistance().getCategory1(), t.getEditDistance().getCategory2(),
        t.getEditDistance().getCategory3(), t.getEditDistance().getCategory4(),
        t.getPepEditDistance().getCategory1(), t.getPepEditDistance().getCategory2(), t.getPepEditDistance().getCategory3(),
        t.getJaroFilter(), engineProperties.getSoundexPermutationWordLimit());
```

The legacy pass reads `AML_SIMILARITY_MATCH_PERCENTAGE_CATEGORY_*`. It does NOT read `AML_SOUNDEX_SIMILARITY_MATCH_PERCENTAGE_*`.

**6.3 Service.** Prepare the customer from the RAW name: hyphens still in it, noise words still in it. Pass the raw request name into `screen(...)` as a new parameter. Do not use `normalizedName`, which has already lost the hyphens (they decide the 10-word limit).

```java
OracleSoundexRoute.Customer soundexCustomer = OracleSoundexRoute.prepare(rawEnglishName, soundexThresholds);
String soundexRoute = OracleSoundexRoute.esRoute(soundexCustomer, allowedGoCodes, "searchableNames").orElse(null);
```

Do this only when an English name is present (`prepare` rejects a blank name). `null` means that nothing can match: leave the route out. If an Oracle caller cleans the name first (two of them use `REMOVE_SPCL_CHAR_SPACE_IND_NM`), pass the same cleaned name here.

**6.4 Query factory.** Pass `soundexRoute` in `SearchParameters` instead of `soundexCodes`:

```java
private static Query createSoundexRoute(String routeJson) {
    return createEnglishRoute(Query.of(q -> q.withJson(new StringReader(routeJson))));
}
```

It stays one nested clause in the same single request, and the label aggregation keeps using the same `Query` object.

**6.5 Candidate.** Add `List<String> oracleSpellings` to `ScreeningCandidate` and fill it in the repository, where the label is decoded:

```java
SoundexKeys.spellingsFromLabel(decoded.value(3), decoded.value(1))
```

**6.6 Block:**

```java
soundexBlock.evaluate(candidate, prepared.soundexCustomer(), candidate.oracleSpellings(), thresholdProperties.getJaroFilter())
        .ifPresent(results::add);
```

**6.7 Label cap** for `SOUNDEX`: start with 50,000 and check that it is below `search.max_buckets` (default 65,536). PEP at 60% is loose: the worst customer in the 11-million test had 37,256 candidates. Keep the existing guard that fails the screening when a cap is reached; a silent cut would be a miss.

**6.8 Clause limit.** A 79-byte name with both thresholds creates about 1,100 clauses. ES 8 sets its own limit from the heap size (at least 1,024). Test your longest names in dev.

---

## 7. Rollout

1. Deploy the mapping and the sync job. Run the full re-sync. The engine is unchanged.
2. Check that no Latin entry is missing the field. This count must be **0**:

```json
GET /<index>/_count
{ "query": { "nested": { "path": "searchableNames", "query": { "bool": {
  "filter":   [ { "terms": { "searchableNames.matchedNameField": ["LATIN_NAME", "AKA_NAME_ENG", "FKA_NAME_ENG"] } } ],
  "must_not": [ { "exists": { "field": "searchableNames.sxKeys" } } ] } } } } }
```

3. Deploy the engine with `exact-soundex-enabled: false`. Alerts must equal today's.
4. Set the flag to `true` in UAT and compare with Oracle. **Expect many more Soundex alerts, mostly PEP**: these are the alerts Oracle already raises and the current Java route misses.
5. Production. To roll back, set the flag to `false`; the extra fields do no harm.

Do not switch the flag on while step 2 is above 0: a name without `sxKeys` cannot be found by the new route.

---

## 8. Proof on your Oracle (UAT or dev, read-only)

Run `oracle_soundex_proof.sql` with F5 and send back the `sxp*.csv` files.

| File | What it settles |
|---|---|
| `sxp1_functions.csv` | 80 function results. Every row must say PASS. Includes round-up, prefix bonus and accents |
| `sxp2_data.csv` | How many stored codes are stale, whether names are upper case and trimmed, how many have hyphens or accents |
| `sxp3_stale_codes.csv` | Examples of stale codes |
| `sxp4_hits.csv` | Every row Oracle finds for 20 invented customers. Java must find each one with the same score |

---

## 9. Tests done here

| Test | Size | Result |
|---|---|---|
| Oracle SOUNDEX, your UAT output | 42 grid values + 120 stored codes | all equal |
| UTL_MATCH, published real Oracle results | 47 values | all equal |
| Real sanction names against literal legacy | 262,693 names × 1,500 customers (up to 6 words), 11.2 million pairs, 29,134 hits | 0 missed by ES filter, 0 by scoring, 0 extra, 0 different scores |
| Difficult random names (small alphabets, hyphens, accents, stale codes, random thresholds) | 2.3 million pairs, 683,568 hits | 0 missed; 141 extra, see limits |
| 7 and 8 words against every permutation | 1,636 pairs, 239 hits | 0 different |
| JUnit | 17 tests | all pass |
| Planted bugs (rounding, pair count, first letter, word limit …) | 11 | 10 caught; the 11th removed a safety check that changed 0 of 3 million results |

**Speed**, Lucene index of 11 million names (262,693 real, the rest recombined from their words), 300 customers, one search thread, 2-core test machine:

| GO code | Names | Search median / p95 | Candidates median / mean | Java scoring median / p95 |
|---|---|---|---|---|
| 507 (70/75/80%) | 4.4 million | **53 / 131 ms** | 3 / 35 | under 0.1 / 0.2 ms |
| 508 (60%) | 5.5 million | **233 / 741 ms** | 3,334 / 5,932 | 3 / 40 ms |
| both in one query | 9.9 million | **287 / 873 ms** | 3,372 / 5,967 | 3 / 42 ms |

This is Lucene alone, not a full Elasticsearch cluster. The nested join, the label aggregation and the network come on top. Shards search in parallel, so more primary shards shorten the search.

PEP is slower because 60% allows about 6 edits in a 16-letter name. That looseness is in the legacy threshold, not in the design. At the general thresholds the same customers have about 38 times fewer candidates (7.5 instead of 285 in the 262,693-name test).

### Limits

- **Long PEP names.** For 10-word names scoring took 0.7 s on average and 2.7 s at worst (at 11 million names). Names up to 6 words stayed below 0.4 s.
- **Stale stored codes.** About 0.2% of Oracle's stored codes no longer fit the name (199,625 of 200,000 were right). Oracle uses the stored code, the new route always the correct one, so these few rows can differ. `sxp2_data.csv` shows how many you have.
- **Exact ties.** If Jaro-Winkler is exactly 80, Oracle's floating point can fall on either side. The new route always keeps the name. It happened in 141 of 2.3 million artificial pairs and in none of the 11.2 million real ones.

---

## 10. The same rounding affects other routes

`EDIT_DISTANCE_SIMILARITY` rounds UP. Earlier notes and files said half-up or used 2 decimals. Affected: `NameSimilarityUtils.editSimilarityPercentage`, `PercentageTokenUtils.maximumAllowedEdits`, `WordRoutes.java`, `WordFilterBlock.java` and the Word Filter gate.

Effect in a test of 969 customers: 8 of 2,050 names at the edit threshold (0.4%) would be missed. Correct formula, integers only:

```java
int similarity = 100 - distance * 100 / longer;   // 69.23 -> 70, 83.33 -> 84
```

Change these files after `sxp1_functions.csv` confirms the rule on your database.

---

## 11. Security and operations

- No class logs anything, and no exception message contains a name.
- `sxKeys` and `sxParts` are derived from personal data: same index access rules as `name`. Do not log the route JSON.
- Metrics: candidates per route, scoring time, label-cap failures, and the count from section 7 step 2 after each full sync.
- Noise words play no role in this pass, so noise changes never need a re-sync for these fields.

---

## 12. Copilot prompts

1. "Add `SoundexKeys.java` to the sync and engine projects, and `OracleSoundexRoute.java`, `WordOrderSearch.java` and `FastSimilarity.java` to the engine, without changing them. Add `OracleSoundexRouteTest.java` to the engine and run it. All 17 tests must pass."
2. "Implement section 5 in `SearchableName` and `ScreeningRepositoryProcessor`. Add a test: a record with `AL-SAUD ALI;AL SAUD ALI` gives one entry with two spellings, and the label round-trips."
3. "Add the two fields of section 4 to the index template and prepare the `PUT _mapping` request."
4. "Implement section 6 behind `exact-soundex-enabled`. With the flag off, the request JSON must be byte-identical to today's."
5. "Write an integration test with a local Elasticsearch: index 1,000 invented names, screen 50, and compare the SOUNDEX results with `OracleSoundexRoute.score` over all names."
