package com.aml.screeningengine.algorithm;

import com.aml.screeningengine.model.CandidateRoute;
import com.aml.screeningengine.model.MatchResult;
import com.aml.screeningengine.model.MatchType;
import com.aml.screeningengine.model.ScreeningCandidate;
import com.aml.screeningengine.soundexroute.OracleSoundexRoute;

import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Soundex pass of AML_SP_CIP_FULL_SCAN. The decision and the scores come from {@link OracleSoundexRoute}: Oracle SOUNDEX
 * digits, Oracle Jaro-Winkler and Oracle edit similarity (rounded up), all for the same customer word order, with the
 * customer name INCLUDING its noise words. GO codes the legacy pass does not screen (e.g. 512) give no result.
 */
public final class SoundexBlock {

    private static final Set<MatchType> ELIGIBLE_MATCH_TYPES =
            EnumSet.of(MatchType.LATIN_NAME, MatchType.AKA_NAME_ENG, MatchType.FKA_NAME_ENG);

    /**
     * @param customer      from {@link OracleSoundexRoute#prepare}, built once per screening
     * @param oracleNames   the spellings behind the candidate, from {@link OracleSoundexRoute#spellingsFromLabel}
     * @param jaroThreshold the Jaro filter used in {@code customer}; only reported in the result
     */
    public Optional<MatchResult> evaluate(ScreeningCandidate candidate, OracleSoundexRoute.Customer customer,
                                          List<String> oracleNames, double jaroThreshold) {
        Objects.requireNonNull(candidate, "candidate must not be null");
        Objects.requireNonNull(customer, "customer must not be null");
        Objects.requireNonNull(oracleNames, "oracleNames must not be null");
        if (!candidate.hasRoute(CandidateRoute.SOUNDEX) || !ELIGIBLE_MATCH_TYPES.contains(candidate.matchedNameType())) {
            return Optional.empty();
        }
        return OracleSoundexRoute.score(customer, candidate.goCode(), oracleNames, null)
                .map(score -> MatchResult.fromCandidate(
                        candidate,
                        CandidateRoute.SOUNDEX,
                        score.customerOrder(),
                        score.editSimilarity(),
                        score.jaroWinkler(),
                        score.editSimilarity(),
                        jaroThreshold,
                        score.appliedEditThreshold(),
                        score.exact()));
    }
}
