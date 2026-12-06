-- ============================================================================
-- FIXTURE FOR VALIDATING phase0b_backlog_remediation_report.sql
--
-- *** NEVER RUN THIS AGAINST PRODUCTION. *** It INSERTS managers and AI
-- verdicts. It exists so the report's clustering rules can be checked against
-- known answers on a disposable database.
--
-- Every row below is the shape of a real production row from the 2026-12-02
-- queue, with the names kept because the rules are about these exact spellings.
--
-- HOW TO USE IT
--
--   docker run -d --name p0b --rm -e POSTGRES_PASSWORD=x -e POSTGRES_DB=verify \
--     postgres:15-alpine
--   # apply Api/src/main/resources/db/migrations/V*.sql in order, psql -1 each
--   psql -f phase0b_report_fixture.sql
--   psql -f phase0b_backlog_remediation_report.sql
--
-- WHAT A CORRECT RUN SAYS. Validated 2026-12-02:
--
--   15 pending rows collapse to 7 distinct people; 8 rows retired if accepted.
--
--   cluster 1  six Alan rows -> one survivor, no field disagreement. The
--              survivor is the row that already holds a purchased approve at
--              high confidence, not merely the newest.
--   cluster 7  three Jon Bouchard rows, flagged "employer disagrees": one
--              person whose employer was retyped, and no rule here knows which
--              employer they meant.
--   cluster 10 two Samer Jeha rows four seconds apart, flagged "role
--              disagrees". They agree on neither employer nor role, which is
--              why an identical name has to be able to link on its own.
--   residue    Tina John and Sarah John at the same employer and role, two
--              minutes apart, are NOT clustered. That is the point of the
--              whole file: a corrected first name and a second person look
--              identical, so a human decides.
--   result 6   one approve verdict against subject_status = 'ghost': the shape
--              roughly 950 of the first 1,098 purchased verdicts had, where the
--              verdict could not change anything because the row was already
--              published.
-- ============================================================================

INSERT INTO managers (name, company, title, status, approval_status, slug, country, state, created_at) VALUES
 -- the six-row Alan cluster, seconds apart, one with the employer not yet typed
 ('Alan Ziemianin','hob nob','Food and Beverage Manager','active','pending_approval','p-alan-1','CA','ON', now() - interval '40 min'),
 ('Alan Ziemianin','hob nob','Food and Beverage Manager','active','pending_approval','p-alan-2','CA','ON', now() - interval '39 min'),
 ('Alan Ziemainin','hob nob','Food and Beverage Manager','active','pending_approval','p-alan-3','CA','ON', now() - interval '39 min'),
 ('Alan Zeimainin','hob nob','Food and Beverage Manager','active','pending_approval','p-alan-4','CA','ON', now() - interval '38 min'),
 ('Alan Zaimiani','hob nob','Food and Beverage Manager','active','pending_approval','p-alan-5','CA','ON', now() - interval '38 min'),
 ('Alan Zaimiani','','Food and Beverage Manager','active','pending_approval','p-alan-6','CA',NULL, now() - interval '37 min'),
 -- the Jon Bouchard prefix chain with a half-typed employer
 ('Jon Bouchard','Lasermaxx','Owner','active','pending_approval','p-jon-1','CA','QC', now() - interval '30 min'),
 ('Jon Bouchard','Mazz','Owner','active','pending_approval','p-jon-2','CA','QC', now() - interval '28 min'),
 ('Jon Bouch','Lasermaxx','Owner','active','pending_approval','p-jon-3','CA','QC', now() - interval '26 min'),
 -- Samer Jeha: title changed, employer appeared, four seconds apart
 ('Samer Jeha','','Salesman','active','pending_approval','p-samer-1','CA','AB', now() - interval '20 min'),
 ('Samer Jeha','City of Calgary','Driver / Operator','active','pending_approval','p-samer-2','CA','AB', now() - interval '20 min' + interval '4 sec'),
 -- THE GUARD: same surname, same employer, two minutes apart, different first name
 ('Tina John','Sunrise Dental','Office Manager','active','pending_approval','p-tina','CA','BC', now() - interval '15 min'),
 ('Sarah John','Sunrise Dental','Office Manager','active','pending_approval','p-sarah','CA','BC', now() - interval '13 min'),
 -- two singletons, one judged and one never reached
 ('Priya Raman','Northwind Logistics','Dispatch Supervisor','active','pending_approval','p-priya','CA','MB', now() - interval '10 min'),
 ('Marcus Oyelaran','Beacon Credit Union','Branch Manager','active','pending_approval','p-marcus','CA','NS', now() - interval '5 min'),
 -- and the published backlog the sweep must never touch
 ('Ancient Ghost Row','Old Employer','Manager','active','ghost','g-ancient', 'CA','ON', now() - interval '3 years'),
 ('Ancient Approved Row','Old Employer','Manager','active','approved','a-ancient','CA','ON', now() - interval '3 years');

-- verdicts already purchased: the Alan rows all judged separately (the waste),
-- the chosen-looking one at high confidence, plus one on a published row.
INSERT INTO manager_auto_reviews (manager_id, verdict, subject_status, confidence, corroboration, reason, model, prompt_version, input_tokens, output_tokens, acted)
SELECT id, 'hold', 'pending_approval', 'low', 'none', 'Nothing public supports this submission.', 'claude-opus-5', 5, 1800, 120, false
  FROM managers WHERE slug LIKE 'p-alan-%';
UPDATE manager_auto_reviews SET verdict='approve', confidence='high', corroboration='partly'
 WHERE manager_id = (SELECT id FROM managers WHERE slug='p-alan-5');
INSERT INTO manager_auto_reviews (manager_id, verdict, subject_status, confidence, corroboration, reason, model, prompt_version, input_tokens, output_tokens, acted)
SELECT id, 'hold', 'pending_approval', 'medium', 'none', 'Plausible, unconfirmed.', 'claude-opus-5', 5, 1700, 90, false
  FROM managers WHERE slug IN ('p-jon-1','p-jon-2','p-jon-3','p-samer-1','p-samer-2','p-tina','p-sarah','p-priya');
INSERT INTO manager_auto_reviews (manager_id, verdict, subject_status, confidence, corroboration, reason, model, prompt_version, input_tokens, output_tokens, acted)
SELECT id, 'approve', 'ghost', 'high', 'none', 'Already published; nothing to change.', 'claude-opus-5', 5, 1600, 80, false
  FROM managers WHERE slug = 'g-ancient';
UPDATE managers SET auto_reviewed_at = now()
 WHERE id IN (SELECT DISTINCT manager_id FROM manager_auto_reviews);
