# STAR examples

One story per section. Tell it in about two minutes. Use a number you actually have.

| Principle | Story |
|---|---|
| Deliver Results | Incentive page before New Year's Eve |
| Insist on the Highest Standards | Master incentive template |
| Earn Trust | Shared circuit the earlier on-calls had closed |
| Ownership | New joiner's rule, then edit address. Two stories, told back to back |
| Think Big, Have Backbone, Invent and Simplify | Same master template. Change the opening line |
| Bias for Action | Same New Year's Eve page. Open on the flag |

The template story is one event for three principles. Start with the line for the principle they asked, then tell the STAR once. Close on the sentence for that principle.

## Deliver Results — incentive page before New Year's Eve

Question this answers: a project under time pressure, and whether you sacrificed quality.

Bias for Action is this same event. Open that one on the flag. Open this one on the date and the quality.

**Situation.** On the driver app, incentives were mostly text. A driver could not easily see which conditions were met and what had been earned. Product wanted the page rebuilt: each condition clickable, with a different look for in progress, success, and failure, across days and time slots. The change was large. The business had promised a heavy incentive push and wanted it live before New Year's Eve, so more drivers would log in. Code freeze was close.

**Task.** Ship it inside that window. A wrong incentive state on that day would have been the failure, so the date did not mean skipping the blockers. Building every edge case in the ephemeral environment would miss the date, because the data setup for each situation took too long.

**Action.** We already had a feature flag at pan India, zone, and city, and it stayed off. We tested the P0 flows and the existing flows before release. In parallel I asked ops to prepare the other situations, about 15 to 20 of them, instead of blocking the release on reproducing every one in the ephemeral environment.

We deployed with the flag off, then validated those situations in production. That pass found 6 or 7 P0 pilot blockers. We fixed them and ran prod sanity before any city was turned on. The flag then went on for a few cities. It behaved as expected, so it went pan India, and later we removed the flag.

**Result.** The page was live before New Year's Eve. The 6 or 7 blockers were fixed while the flag was still off, so the GTM the drivers saw started only after those fixes and the prod sanity. The feature is now live pan India with no flag.

If they ask why:

1. The build was in production before the date. Drivers were not on it yet. The flag stayed off for the whole country until the pilot blockers were fixed, and the first enablement was a few cities.
2. P0 and the existing flows were tested before the deploy. The cases we moved were the ones whose data setup was the slow part. Ops had those situations ready, and we checked them in production while no driver could see the page.
3. A worse blocker would have left the flag off. We would have missed the preferred date rather than show a wrong incentive state.

## Insist on the Highest Standards — master incentive template

Question this answers: the bar felt too high to the team, and you held it so the next incentive would not rebuild the work.

Think Big, Have Backbone, and Invent and Simplify use this same event. Ownership and Deliver Results do not.

| Principle | Open with |
|---|---|
| Insist on the Highest Standards | A merge of two templates would have to be redone at the next incentive. I held the bar at one master template when six weeks felt too long. |
| Think Big | The PRD automated two incentives. I set the direction to one template for every incentive we would add later. |
| Have Backbone; Disagree and Commit | Engineering and product wanted the two-week merge. I disagreed, the decision moved to the six-week plan, and I delivered that plan. |
| Invent and Simplify | I stepped back from the two-template ticket. One master template and one Databricks job replaced a new automation job for every incentive. |

**Situation.** The PRD asked us to merge two incentive types into one simplified template, and to build an automation job that creates those rules. I owned the project. The plan on the table was two weeks, covering the two incentive types ops used most.

**Task.** While I was solutioning, I had to decide whether that merge was the thing to build. The next PRD would ask us to fold in one more incentive, and ops would switch formats each time.

**Action.** I went through the rule code. Each incentive had its own conditions and bonus expressions. Merging only the two frequent ones left the next type as another project.

I proposed one master template that holds the conditions and the bonus expressions. Ops skip whatever a given incentive does not use. One Databricks job creates the rules for every type.

The team disagreed. My estimate was about six weeks, including testing, against their two weeks. The change crossed services, because the existing flows and the new template both had to keep working. They wanted the automation out quickly.

I made the case with engineering, then with my senior manager, and I kept the discussion going with product and ops. A new format at every incentive would confuse ops, and the two-week merge was a short-term win we would rebuild. They asked for the effort. I put it at six weeks. We got alignment on that, and the decision became the master template.

I solutioned it, wrote the Databricks job, ran the end-to-end testing, and we deployed inside the six weeks.

**Result.** Ops upload any incentive type on the same template. They later added login bonus and rain incentive on that same template, with the same job. A new request type is a two or three line change in the script. The separate automation jobs became one job. Ops do not stand up a new job each time a template appears.

Close on the principle they asked:

- **Insist on the Highest Standards.** The two-template merge would have been rebuilt at the next PRD. The six weeks felt too long to the team. The bar was one template that stays fixed, and login bonus and rain incentive landed on it with no new job.
- **Think Big.** Two incentives would have been a small result. One template is the direction every later incentive now follows.
- **Have Backbone; Disagree and Commit.** I disagreed with the two-week merge and said so to engineering, product, and my senior manager. Once the decision was the six-week plan, I executed that plan and shipped it on time. This is the case where the decision moved to the proposal. It is the story where the challenge changed the plan, and then you committed to the harder plan.
- **Invent and Simplify.** The simpler system for ops is one template and one job. They skip unused conditions. A new incentive is a few lines, not a new automation project.

## Earn Trust — the shared circuit

Question this answers: earlier on-calls had closed it, you found the cause, and the team trusted that trace. Also answers tough feedback, if they ask what the manager said.

Same incident as Dive Deep. If both principles are in one round, tell this short version here and keep the longer trace for Dive Deep.

**Situation.** Order earnings misses were climbing, and two or three earlier on-calls had closed them as normal volume. The dashboards were green, so the team had not found a cause. In the TRM my manager told me to go deeper and show the fix that week.

**Task.** Find what those on-calls had missed, show the team the trace, and fix it inside that week.

**Action.** The earnings path still looked healthy: retries, queue, and latency. The errors were `circuit open`. I checked the external team, then listed every flow on that same client. A second flow was timing out after a release, and those failures were opening the one shared circuit, so earnings failed fast. I showed that trace in the TRM, we adjusted that flow's timeout, and I asked for a circuit breaker per flow.

**Result.** The misses stopped inside the week, including through New Year's Eve. The next TRM had the cause, not another green dashboard. Each flow now has its own circuit. The team stopped closing the miss as normal volume.

## Ownership — a new joiner's rule, then edit address

Two stories. Tell the first, then the second. Each one is short. Neither is the master template, and neither is the New Year's Eve page.

### A new rule type, solved on the existing template

Question this answers: the work was assigned to someone else, and you still owned the outcome past a short-term fix.

**Situation.** A new joiner had just joined the team. The manager asked him to solution, build, test, and deploy a new rule type. The rule had a different expression, and the system had to support it. The change crossed services. I was on other projects.

**Task.** In his solutioning I saw a special case: a branch that said, if the rule is this type, handle it here. That would ship this rule, and the next new type would need another branch.

**Action.** I asked him to solution it again on the existing template. A new type should add one expression and inherit the rest, so the next type does not grow another branch. The team agreed.

I asked my manager to move the solutioning to someone who had been on the team longer, so the cross-service edge cases would be in the room. He kept the new joiner on it, with senior support, because I was already on other projects.

The generic change went in. The edge cases had not been checked. He had described the approach and stopped there. I stayed on it from the solution review through the PR and the testing. I listed the flows he had to run, how to validate each one, how the doc should look, and the test cases. I reviewed the PR and the test pass. For the release I sat with him on the configs and the rollout.

**Result.** The release worked, and the new rule type behaves as expected. A later type can add an expression on that template. The team called out the guidance, and the edge cases were part of the release rather than a follow-up.

### Edit address, after the owner left

Question this answers: a project you did not start, a tight date, and you took it through the issues after release.

**Situation.** Edit address lets a customer change the drop location after the order is picked up, while the driver is already on the way. Another developer owned it. I was on a different project. He was leaving the company, and the rest of the project was handed to me: the remaining testing, the release, and the issues that showed up after it.

**Task.** Learn the design he had already written, keep the date, and leave the feature working with the other teams that shared the flow. I did not ask for more time.

**Action.** I went through his solutioning and the changes until I had the flow at L1 and L2. I took the remaining testing and the data setup, and I kept the other teams current because the path was not only ours.

After the release, issues came up. I used his design to find where the flow was wrong, proposed the fix, implemented it, and released it.

**Result.** The feature went out on the original date. The context switch did not move that date. After the follow-up release, edit address worked as expected from our side, including the drop change while the driver is on the way.

## Are Right, A Lot — fixed template, then a JSON parser

Question this answers: a decision without the full information. What you assumed, and what you changed when a new fact arrived.

This is the later chapter of the automation job. Login bonus and rain incentive stay in the template story. Those reused conditions the job already had.

**Situation.** The automation job for the master template had to create every incentive rule. Ops said the template would not change.

**Task.** Choose how the job would turn a row into rules. I could parse the template JSON, or I could inject the known condition variables directly.

**Action.** I injected the variables directly. Ops had said the template was fixed, so a parser would have been new complexity for a shape that was not going to move. The job did not need to read the template structure.

Product later added a new condition, a joining bonus, and said the requirement had changed. The job needed to be extensible. I changed it to parse the template JSON and inject the variables from that JSON.

On the next job, weekly incentives, ops again said the template might not change often. I still passed the JSON and injected the variables dynamically, so one job covers different templates.

**Result.** The first job matched the fixed template ops had described. When the requirement moved, that job started reading the template. Weekly incentives was built that way from the start.

## Dive Deep — order earnings misses

Question this answers: debug a production issue down to the root cause, when the dashboards say nothing is wrong.

If they ask for a number, use the real weekly miss count before and after. Do not invent one.

Same incident as Earn Trust. If both principles are in one round, keep the longer trace here.

**Situation.** Order earnings were missed every week. A small miss count was normal, and earlier on-calls treated it that way. Over the following weeks the count kept rising, while latency, queue depth, and retries still looked healthy. A New Year's Eve event was close, so the same miss rate would land on a much bigger order volume.

**Task.** I was on call. I had to find why the earnings misses were climbing before that event. The healthy dashboards were the thing that had kept the earlier on-calls from finding it.

**Action.** I started on the earnings path. The logs were clean. Retry with backoff was working. The queue was not full, and the earnings latency looked normal, so a backed-up queue was not opening the circuit.

Our earnings errors were `circuit open` and timeout. I checked with the external service team. Their latency was normal, and these earnings calls were not showing up as slow work on their side. The circuit-breaker expression also looked correct. That path was a dead end.

I listed every flow in our service that calls the same external client. A different flow was timing out at their end. Those timeouts counted as failures on the one circuit attached to the client. When that circuit opened, the earnings flow failed fast with `circuit open`. That is why earnings latency still looked fine and why the earnings queue never filled. The misses were caused by the other flow.

I walked the team through that trace. The rise started with a version upgrade on the second flow, and that upgrade had made it a bit slower, enough to cross its timeout. We adjusted the timeout for that flow to the new latency. I also insisted the circuit breaker move from the shared client to each flow, so one flow's failures cannot open the circuit for the others.

**Result.** After the timeout change, the climbing earnings misses stopped, including through the New Year's Eve event. Each flow now has its own circuit. A slow call stays inside the flow that made it.

If they ask why:

1. The earnings dashboards stayed green because those calls died locally at the open circuit. They never waited, and they never filled the queue. The failures that opened the circuit were on the other flow.
2. Raising the timeout stopped this incident. The shared client circuit was what let one flow take earnings down with it. A breaker per flow is what keeps the next slow flow from doing the same thing.
3. The miss count started rising with that version. The second flow's timeouts lined up with the upgrade, and they dropped once its timeout matched the new latency.

## Bias for Action — same New Year's Eve page

Question this answers: a reversible decision where speed mattered, and you took a calculated risk.

The STAR is the Deliver Results section. Open with this line: the flag stayed off, we checked the remaining situations in production, and a worse blocker would have left the flag off rather than show a wrong state.

## Learn and Be Curious — calibration export extension

Question this answers: you learned something new and used it on a real project.

Success and Scale Bring Broad Responsibility is a different story. This one does not answer it.

**Situation.** Leadership shut Genie down, and I had about a month. Cursor had just become popular, and I was barely using it. I wanted to learn how to prompt well enough to build something real, not only try the tool. An AI hackathon was running in the company at the same time.

**Task.** The hackathon asked for a Chrome extension. A manager opens SuccessFactors, clicks export, and gets a Google Doc in the appraisal calibration format. I had not built a Chrome extension before.

**Action.** I spent that month learning how to prompt, then used the hackathon days to build it. The app was Node.js. I did not know the extension APIs, so I learned them through the tool and kept changing the prompts until the exported doc matched the format the problem asked for.

I shared it with the Learning and Development team that ran the hackathon. They asked for a few changes so they could use it in real calibration, not only in the event. We had several discussions after the hackathon, and we shipped those changes.

**Result.** I won the hackathon. Managers across Swiggy still use it. At promotion time they open SuccessFactors, export, and the calibration doc is created in the required format.

## Customer Obsession — tips kept out of suppression

Question this answers: a customer need you found and solved, beyond the ticket.

If they ask for a number, use the real count of drivers or the tip amount that was paid back. Do not invent one.

**Situation.** I was building suppression. For a chosen driver it replaces the existing incentive rules with a suppression amount, so we can pay that driver differently and get more login hours. While I was in the rules, I saw that suppression was also removing the tip. The tip is money the customer left for that driver. It is not an incentive rule.

**Task.** Stop the tip from being suppressed. The feature did not ask for this. The driver had already earned that amount.

**Action.** I raised it with product and opened a thread. We had several discussions with product, leadership, and the other stakeholders. The decision was that a tip is paid to the driver even when suppression replaces the incentive rules. I changed the rules so the tip is left out of suppression. Tips that had already been removed were paid back through a manual payout.

**Result.** A suppressed driver still receives the customer's tip. Drivers who had already lost a tip were paid that amount back. The suppression feature still changes the incentive pay. It no longer takes the tip with it.
