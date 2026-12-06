package org.werkpages.service;

import io.vertx.sqlclient.Row;

import java.util.List;

import static org.werkpages.service.DiscoveryTypes.*;

/**
 * The five confidences, derived from what code can establish. <b>Free.</b>
 *
 * <h2>Why this exists rather than waiting for the metered resolver</h2>
 *
 * <p>Without it the pipeline is inert. Every candidate starts at {@code LOW} on all five, the
 * publication gate requires {@code HIGH} identity and intent, and so nothing can ever publish
 * however much evidence arrives: the engine would sit forever deferring candidates it had already
 * resolved. An earlier draft left the confidences to stage 6 alone, which means the system does
 * nothing at all until a metered call has been made about every candidate - the opposite of the
 * design's own rule that nothing reaches a metered stage until the free stages have exhausted what
 * code can establish.
 *
 * <p>So the free stages score what they can prove, and the metered resolver's job narrows to the
 * cases they cannot: which of several retrieved candidates a set of observations describes, and
 * whether a near-match is one person or two. Where it has run, its answer wins - see
 * {@link #mergeWithResolver}.
 *
 * <h2>What each confidence may and may not be derived from</h2>
 *
 * <p>The hard rule, and the reason this is a separate class with its own tests:
 * <b>{@code distinct_sessions} appears nowhere in {@link #identity}.</b> Repetition across sessions
 * is gameable with fresh tokens, because the episode token is per-tab, and an earlier revision had
 * it raise identity confidence "legitimately" while the publication gate required high identity
 * confidence - leaving an indirect path to publication for anybody willing to search their own
 * fabrication ten times. Repetition ranks spellings and sets research priority. That is all.
 */
public final class DeterministicConfidence {

    private DeterministicConfidence() {}

    /**
     * Scores a candidate from its own observations and what was retrieved alongside it.
     *
     * @param reconciled   the candidate's reconciled fields and how they were asserted
     * @param liveMatches  live managers retrieved as possible duplicates
     * @param otherCandidates open candidates retrieved as possibly the same person
     * @param companyResolved whether the employer resolves to a real {@code companies} row
     */
    public static Confidences score(CandidateAssembly.Reconciled reconciled,
                                    List<Row> liveMatches, List<Row> otherCandidates,
                                    boolean companyResolved) {
        return new Confidences(
            identity(reconciled, otherCandidates),
            employment(reconciled, companyResolved),
            title(reconciled),
            duplicate(reconciled, liveMatches),
            intent(reconciled));
    }

    /**
     * Is the search subject resolved: do these observations describe ONE person, and is it clear
     * which?
     *
     * <h2>Intent is NOT identity, and conflating them was a defect</h2>
     *
     * <p>An earlier version returned LOW unless the name had been asserted in a submitted search or
     * a started rating, which made one Search click raise identity to HIGH. Clicking Search
     * establishes <b>what somebody intended to do</b>. It is no evidence whatever that the named
     * person holds that job, or even that the observations describe one resolvable person.
     *
     * <p>Worse, {@link #intent} also returns HIGH on the same click, so a single event satisfied
     * two independent publication preconditions. Under C+ that left the employer existing as the
     * only remaining check - which is precisely the "fifty managers at one real employer" attack the
     * specification says C+ does not defeat, made easier rather than harder.
     *
     * <p>So the assertion events have moved out of this method entirely. They belong to
     * {@link #intent}, and they qualify a candidate for research. Identity here measures one thing:
     * <b>is the search subject resolved</b> - do these observations describe one person, and is it
     * clear which. Whether that person really holds the job is employment, decided by evidence and
     * policy.
     *
     * <p>HIGH requires all of:
     *
     * <ul>
     *   <li><b>a name with at least two tokens.</b> A single token is not a person this product can
     *       publish a profile for, and it is also the shape most keyboard noise takes;</li>
     *   <li><b>no conflict on the name.</b> A conflict means the values are not variants of one
     *       another, which is two people or a mistake, and either way not a resolved subject;</li>
     *   <li><b>a name chain that is not wide.</b> Grouping is transitive, so a subject can hold
     *       names whose extremes are not variants of one another - four spellings of one surname, or
     *       two colleagues of similar name at one employer, which code cannot tell apart;</li>
     *   <li><b>no other open candidate retrieved that is NOT a variant of this one.</b> Something
     *       near this name that is not the same name is exactly the ambiguity the metered resolver
     *       exists for, so code must not claim to have settled it.</li>
     * </ul>
     *
     * <p>MEDIUM where the name is clean but the chain is wide or something near it was retrieved.
     * LOW where the name itself is unusable.
     *
     * <p><b>Nothing here counts sessions.</b> Ten searches for one fabricated name produce exactly
     * the same identity confidence as one.
     */
    public static Confidence identity(CandidateAssembly.Reconciled reconciled,
                                      List<Row> otherCandidates) {
        String name = reconciled.normalized(F_NAME);
        if (name.isEmpty()) return Confidence.LOW;
        if (reconciled.conflicted().contains(F_NAME)) return Confidence.LOW;
        if (!name.contains(" ")) return Confidence.LOW;

        /*
          THE GROUPING HAD TO ASSUME SOMETHING, so this is not a resolved subject. See
          CandidateAssembly.nameChainIsWide: the queue still collapses, and publication waits for a
          person or for independent evidence.
        */
        if (reconciled.nameChainWide()) return Confidence.MEDIUM;

        /*
          THE SIGHTINGS DISAGREE ABOUT WHERE THIS PERSON IS, which for one name at one employer is
          the namesake signal and nothing else.

          A country reaches an observation only when somebody ANSWERED the location question - the
          form's default is deliberately not sent - so two different countries for one name at one
          employer are two people stating two different things, not a visitor's address leaking in.
          Reporting HIGH there would be the same mistake as the equal-name skip below: confident
          because nothing was looked at.

          THE TITLE IS IN THIS LIST TOO, and it is the only signal left when two namesakes share
          an employer AND a country. Two different titles at one employer is the case where
          nothing else can tell them apart: no conflicting location, and no live profile to compare
          against.

          MEDIUM rather than LOW for all three, because these are exactly the questions the metered
          resolver exists to settle and it can see the whole set. Each has an innocent reading and
          a namesake reading, and code cannot choose between them:

            - two countries: two people, or one who moved;
            - two titles: two people, or one who was promoted, or one somebody typed loosely.

          So this is a QUESTION and never a verdict. LOW would put it permanently beyond the
          resolver's reach, since mergeWithResolver may raise MEDIUM to HIGH and may never raise
          LOW - and that would turn "somebody relocated" into "a different person" by default,
          which is its own wrong answer.

          The cost is real and accepted: a title disagreement is common, so more candidates need a
          metered resolution before they can publish. The alternative is publishing a profile that
          is two people, and the whole point of the resolver is to be worth paying for in exactly
          this case.
        */
        for (String distinguishing : List.of(F_COUNTRY, F_STATE, F_TITLE)) {
            if (reconciled.conflicted().contains(distinguishing)) return Confidence.MEDIUM;
        }

        boolean ambiguous = false;
        if (otherCandidates != null) {
            for (Row other : otherCandidates) {
                String otherName = normalize(other.getString("n_name"));
                if (otherName.isEmpty() || otherName.equals(name)) continue;

                /*
                  A PREFIX IS AMBIGUOUS. A MISSPELLING IS NOT. This is the distinction, and
                  collapsing it is the prefix error the retrieval/resolution split exists to fix.

                  "John Lee" and "John Leeman" at Microsoft: both are real surnames, so one being
                  the start of the other is no evidence at all about whether they are one person.
                  Same for "Rohini Pra" and "Rohini Prabhakar", which may be one name being typed
                  or may not. Code must not settle either, and an earlier version of this method
                  scored both HIGH because nameVariantCandidate - correctly, for RETRIEVAL - treats
                  containment as a reason to look.

                  "Ziemianin" and "Zaimiani" are nine letters apart in two places with neither a
                  prefix of the other. Two real surnames do not do that; a person correcting a
                  spelling does, repeatedly, which is what seventy-six of the ninety-five held rows
                  in production were.
                */
                boolean prefixRelated = otherName.startsWith(name) || name.startsWith(otherName);
                if (prefixRelated || !nameVariantCandidate(name, otherName)) {
                    ambiguous = true;
                    break;
                }
            }
        }
        return ambiguous ? Confidence.MEDIUM : Confidence.HIGH;
    }

    /**
     * Does this person hold this job at this employer?
     *
     * <p>Never HIGH from the free stages, and that is the point. Employment is the contestable
     * fact: the only things code can establish are that an employer was named, that it resolves to
     * a real row, and that somebody asserted the relationship. None of those is evidence that the
     * person holds the job, which is why C+ is plausibility-based publication rather than
     * verification, and why this returns MEDIUM at best.
     *
     * <p>Raised to HIGH only by {@code candidate_evidence} with {@code outcome = supports}, which
     * the decision engine reads directly rather than through this number.
     */
    public static Confidence employment(CandidateAssembly.Reconciled reconciled,
                                        boolean companyResolved) {
        if (reconciled.normalized(F_COMPANY).isEmpty()) return Confidence.LOW;
        if (reconciled.conflicted().contains(F_COMPANY)) return Confidence.LOW;
        if (!reconciled.assertedTogether()) return Confidence.LOW;
        return companyResolved ? Confidence.MEDIUM : Confidence.LOW;
    }

    /**
     * Is this title plausible for this kind of organisation?
     *
     * <p>HIGH when the title survived {@code house_job_title}'s own canonicalisation - that is,
     * when its normalised form matches a {@code job_titles} catalogue entry or is a well-formed
     * free-text title of the shape real titles take. Code checks the shape; the catalogue check is
     * the caller's, because it is a query.
     *
     * <p>Deliberately generous, because plenty of real titles are company-specific and this
     * product's title picker accepts free text for exactly that reason. The gate it feeds is about
     * catching "asdf" and "Director of Director", not about policing job titles.
     */
    public static Confidence title(CandidateAssembly.Reconciled reconciled) {
        String title = reconciled.normalized(F_TITLE);
        if (title.isEmpty()) return Confidence.LOW;
        if (reconciled.conflicted().contains(F_TITLE)) return Confidence.LOW;
        if (title.length() < 2 || title.length() > 100) return Confidence.LOW;

        int letters = 0;
        for (int i = 0; i < title.length(); i++) {
            if (Character.isLetter(title.charAt(i))) letters++;
        }
        if (letters * 2 < title.length()) return Confidence.LOW;

        // A title that is only a repeated word - "director director" - is noise rather than a job.
        String[] tokens = title.split("\\s+");
        if (tokens.length >= 2) {
            boolean allSame = true;
            for (String t : tokens) if (!t.equals(tokens[0])) { allSame = false; break; }
            if (allSame) return Confidence.LOW;
        }
        return Confidence.HIGH;
    }

    /**
     * Does this duplicate a profile that is already published?
     *
     * <p>HIGH when exactly one live manager matches on BOTH the normalised name and the normalised
     * employer. HIGH here BLOCKS publication and is what routes the candidate to association
     * instead, so it is deliberately only set on an exact match: a near match is a reason to look,
     * never a conclusion.
     *
     * <p>MEDIUM when something live matched on the name but not the employer, which is a real
     * possibility worth a person's attention and not grounds for either action.
     */
    public static Confidence duplicate(CandidateAssembly.Reconciled reconciled,
                                       List<Row> liveMatches) {
        if (liveMatches == null || liveMatches.isEmpty()) return Confidence.LOW;
        String name = reconciled.normalized(F_NAME);
        String company = reconciled.normalized(F_COMPANY);

        int exact = 0;
        boolean nameOnly = false;
        for (Row m : liveMatches) {
            String theirName = nz(m.getString("n_name"));
            String theirCompany = nz(m.getString("n_company"));
            if (name.equals(theirName) && company.equals(theirCompany)) exact++;
            else if (name.equals(theirName)) nameOnly = true;
        }
        if (exact == 1) return Confidence.HIGH;
        /*
          TWO EXACT MATCHES IS NOT MORE CERTAIN, IT IS LESS. Two people of one name at one employer
          is an ambiguity, and reporting HIGH would route it to automatic association - closing a
          candidate against one of two live profiles that already carry ratings, which is how
          somebody's rating ends up attributed to the wrong person. MEDIUM sends it to a human.
        */
        if (exact > 1 || nameOnly) return Confidence.MEDIUM;
        return Confidence.LOW;
    }

    /**
     * Was somebody genuinely looking this person up?
     *
     * <p>HIGH for a submitted search or a started rating: both are somebody doing something
     * deliberate. A started rating is the strongest statement of intent short of submitting one.
     *
     * <p>MEDIUM for a candidate built only from snapshots that nonetheless carries a full set of
     * fields - somebody filled the form in and did not press anything, which is a real visitor who
     * changed their mind rather than noise.
     *
     * <p>LOW for a bare snapshot, which is what the publication gate refuses. That is the
     * conservative reading of a keystroke and it is deliberate: an abandoned half-typed name is the
     * case the whole drop-off capture exists to KEEP, and keeping it is not the same as publishing
     * it.
     */
    public static Confidence intent(CandidateAssembly.Reconciled reconciled) {
        if (reconciled.explicitSearch()) return Confidence.HIGH;
        if (reconciled.assertedTogether()) return Confidence.HIGH;
        boolean complete = !reconciled.normalized(F_NAME).isEmpty()
                        && !reconciled.normalized(F_COMPANY).isEmpty()
                        && !reconciled.normalized(F_TITLE).isEmpty();
        return complete ? Confidence.MEDIUM : Confidence.LOW;
    }

    /**
     * Combines the free score with the metered resolver's, where the resolver has run.
     *
     * <p>The resolver wins on {@code identity} and {@code duplicate}, which are the two questions
     * it was asked and the two that need the whole retrieved set in view. It does NOT override
     * {@code employment}: that is decided by evidence and policy, and letting a model raise it
     * would route round the publication gate rather than passing through it.
     *
     * <p>And it may only LOWER identity, never raise it above what the free stages concluded... with
     * one exception, stated because it is the whole reason the resolver is worth paying for: it may
     * raise identity from MEDIUM to HIGH, because MEDIUM is exactly the verdict the free stages
     * return when they have found an ambiguity they cannot settle. It may not raise LOW to HIGH,
     * because LOW means a conflict, a one-token name or no assertion at all, and none of those is a
     * question about which of several candidates is meant.
     */
    public static Confidences mergeWithResolver(Confidences free, Confidences resolver) {
        if (resolver == null) return free;

        Confidence identity = free.identity();
        if (resolver.identity() == Confidence.LOW) {
            identity = Confidence.LOW;
        } else if (free.identity() == Confidence.MEDIUM && resolver.identity() == Confidence.HIGH) {
            identity = Confidence.HIGH;
        } else if (free.identity() == Confidence.HIGH && resolver.identity() == Confidence.MEDIUM) {
            // The resolver saw something the free stages did not. The cautious value wins.
            identity = Confidence.MEDIUM;
        }

        // The resolver may only RAISE duplicate suspicion, never lower it: the free check is an
        // exact match on name and employer, and a model disagreeing with a string equality is not
        // a reason to publish a second profile for somebody who already has one.
        Confidence duplicate = resolver.duplicate().atLeastHigh()
            ? Confidence.HIGH : free.duplicate();

        return new Confidences(identity, free.employment(),
                               free.title(), duplicate, free.intent());
    }

    private static String nz(String s) { return s == null ? "" : s; }
}
