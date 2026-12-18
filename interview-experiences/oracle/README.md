# Oracle IC3 Interview Experience (OCI) | 3 YOE | November 2026

**Role:** Oracle Cloud Infrastructure Engineer 3 (IC3). Offered IC2.
**Experience:** 3 years, currently an SDE-1 at a product startup
**Result:** Cleared the loop. Offered IC2, and I declined.

A recruiter reached out to me on LinkedIn and asked me to share a few things:

- my resume
- my experience
- my salary expectations

Once I had shared those, I was scheduled for a call with HR. She asked about my current work. She also explained the work on the team, and how the interview process would go. She said she would share my resume with the hiring manager. If the hiring manager was fine with it, they would schedule the coding rounds.

After 2 or 3 days, I got an email for the first coding round. I picked a slot and gave that round.

## First coding round: DSA (about 1 hour)

The first few minutes were an introduction. The interviewer asked about my current work, how I have managed it, and a couple of questions around that.

Then I was given one DSA question. It was about the maximum amount of work that can be done in a sequence. The optimal solution uses a priority queue. I did not start there.

- **Brute force.** I solved it with recursion.
- **Better.** I tried to speed that up with memoization.
- **Optimal.** The interviewer gave a small hint that a priority queue would help. With that hint, I reached the optimal solution.

The last 20 minutes were behavioral, and they were taken seriously. The questions were:

- In your on-call rotation, what kind of problems did you deal with, and how did you fix them so the next person on call has an easier time?
- What challenges did you face in your current project, how did you handle them, and how did you still deliver the results on time?

## The loop

About one week later, the scheduling team called. They said I would be pulled into a loop of 4 rounds, and I had to pick the dates.

I asked them to put two rounds on one day and two rounds on the next day. The order did not matter to me. I said this with confidence, because I had already prepared DSA, low-level design, and high-level design, and I wanted to give the interviews as soon as possible. The team scheduled all 4 rounds that way.

## Loop round 1: Behavioral

This round was with a senior engineering manager who has 13 years of experience. It was behavioral from start to finish. The questions were mostly about:

- challenges in my work
- a conflict with a teammate or with my manager, and how I resolved it
- what I have learned
- what I have done better
- how I want to grow over the next few years
- if I were in the same situation again, what I would do better
- why I would join Oracle
- why I would leave my current job

The interviewer seemed comfortable with my answers.

## Loop round 2: Hiring manager

This round was later the same day, at night. The first 30 minutes were behavioral again, mostly about how I would manage the work.

Then I was asked, from the start, to implement a transactional key-value store. It had to support:

- eviction, with both LRU and LFU
- expiry with TTL

Before writing code, I cleared the requirements, including whether nested transactions are allowed. I implemented it only after that. The follow-ups then moved to consistency and multi-threading.

One follow-up was: if two threads try to update the same key in two different transactions, how do you handle it?

I used optimistic locking:

- each key has a version number
- when a thread reads the key, it notes the version
- when it writes, the update goes through only if the version is still the same
- if the version has changed, the update is rejected
- that transaction rolls back and starts again

A few more follow-ups stayed on the same idea, and I answered them. The interviewer seemed satisfied.

## Loop round 3: Coding

This round was the next afternoon. It was a coding round, and the question was straightforward. I had to implement a circular queue, with the basic operations:

- add
- delete
- update
- print
- search

I implemented it with an array, and I added checks for the edge cases.

The interviewer was not only checking whether the logic worked. He also looked at:

- how the code was written
- the class names
- how edge cases were handled
- what happens when the input is wrong

On a wrong input, he asked whether I would print a message or throw an exception. He then took it one step further. If this were shipped as an open-source library, how should a bad input be handled? Print it, or return an exception?

I said I would throw an exception. The caller should know what went wrong. If the library only prints a message, the person using it cannot tell what is wrong in their own code.

He also asked why I chose an array, and why not a linked list. From there he drilled into the thinking, the trade-offs, the time complexity, and the space complexity. There were a few behavioral questions at the end as well. He seemed satisfied with the answers.

## Loop round 4: DSA

This round was that evening. We started on the question almost immediately.

The problem was a hard variant of topological sort, with dynamic programming in it. I had to find the minimum time to complete all the tasks, when there is a required gap between them. I identified the approach, explained the thought process, and started coding.

The bug was in how I used the `ArrayDeque`. I was inserting at the back, which is correct for a queue. I then removed from the back as well, with `removeLast`, instead of removing from the front. That turns the deque into a stack. I did not do it on purpose. I overlooked it.

Because of that, the answer did not match the expected output. I debugged the steps more than once. I kept checking other parts of the code and missed this one. The interviewer could see what I was trying to do, because I had explained the approach clearly. We ran out of time before the bug was fixed.

## Result

About one week later, I got a call saying I had cleared the loop and I was selected.

On the first HR call, I was told the interview was for an IC3 position. After the rounds, the managers and the interview panel discussed the performance. Based on that, the level was downgraded from IC3 to IC2.

The offer at IC2 was:

- fixed base of 30.5 LPA, and this already includes PF and gratuity
- stocks of about 57,000 USD
- vesting of 40%, 30%, 20%, and 10% over four years

With the first-year vest, the first year came to roughly 50.5 LPA. I declined the offer.
