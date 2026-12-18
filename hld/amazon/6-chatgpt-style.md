# 6 — ChatGPT-style system

A user starts a conversation and asks a question. The reply uses the earlier turns of that same conversation. The user can switch models, and a plan limits how many questions they can send.

The model weights are the same on every replica. The conversation lives in Postgres. Each call sends the new question plus the recent turns. The replica forgets them when the call ends.

## From the board

Already right:

1. Gateway to an agent service, which loads the conversation and calls the model with the question plus that context.
2. A conversation table, and a responses table with conversation id, question, response, and model type.
3. New conversation, context from earlier questions, switch models, rate limit by plan.
4. History still opens if generation is down. Writes stay consistent.

Added here:

1. The user message is committed as `PENDING` before the model is called.
2. A queue sits after that commit. Model replicas pull at GPU speed.
3. The worker that called the model writes the answer. That write is the callback.
4. The rate limit is a Redis counter, checked before the enqueue.
5. Context is the recent message rows, sent inside the prompt. A replica is not pinned to a user.

## Functional

1. Start a conversation and send a question.
2. The answer uses the earlier turns of that conversation.
3. Switch the model for a conversation. The answer row stores which model answered.
4. Rate limit per user, based on the plan.

Out of scope: training the model, browsing the web, and a ranker that picks a "best" model by itself.

## Non-functional

1. Many users generate at once. One conversation generates one reply at a time.
2. The user message is durable before the GPU starts. A retry uses the same message id.
3. Tokens can stream while the answer is still running. The saved answer is the Postgres row.
4. History reads work when the model pool is down. A new answer waits.
5. Over the plan, the question is rejected before it reaches a GPU.

## Diagram

```mermaid
flowchart LR
  C[Client] --> API[Agent API]
  API -->|PENDING user message plus outbox| PG[(Postgres)]
  API -->|plan counter| REDIS[(Redis)]
  PG --> K[[message.generate]]
  K --> W[Worker]
  W -->|recent turns plus question| GPU[Model replicas]
  W -->|answer READY| PG
  C -->|history and the answer| API
```

Read the arrows in this order.

```text
1. POST /v1/conversations/{id}/messages
     Redis: one more question for this user in the plan window
     over the plan → reject, no row
     one Postgres transaction:
       user message, status=PENDING, model, client_message_id
       outbox row message.generate
     return 202 and the message id
     the API thread is free

2. Relay reads the outbox and publishes Kafka
     key = conversation id
     one conversation stays in order
     different conversations run in parallel

3. Worker consumes message.generate
     load the last turns of this conversation from Postgres
     prompt = those turns + the new question
     call any free replica of the chosen model
     stream tokens to the client if the client is still listening
     one insert: assistant message, status=READY, full text, model
     the same client_message_id returns the row that already exists

4. GET /v1/conversations/{id}/messages
     Postgres, replica is fine
     PENDING → question saved, answer not ready
     READY   → question and answer
```

Kafka carries "this question is saved, generate a reply." The worker writes the answer. The model does not write Postgres. Postgres does not talk to Kafka. The relay does, from the outbox row written in step 1.

## Back-of-envelope

A message row is about 1 KB. The slow part is the GPU, on the order of several seconds per reply.

One replica answers one reply at a time. A reply of about 10 seconds is about 6 replies a minute on that replica. A thousand replies in flight at once is about a thousand replicas. Extra API machines hold connections and commits. They do not make one GPU faster.

## Data

Postgres `conversations`

| Column | Why |
|--|--|
| conversation id | primary key |
| user id | whose chat, and whose plan |
| model | which replica pool the next question uses |
| summary | optional short memory when the thread is long |

Postgres `messages`

| Column | Why |
|--|--|
| message id | primary key |
| conversation id | the thread |
| client message id | unique with the conversation. A retry is the same row |
| role | `user` or `assistant` |
| body | the question or the answer |
| status | `PENDING`, `READY`, `FAILED` |
| model | the pool that answered. Empty on the user row until you care |

The board's `context` column is this message list. The last turns are loaded per call. `summary` is only there so an old thread does not send every row forever.

Redis `plan:{userId}` → count in the current window, with a TTL. Checked before the enqueue. Redis down: the limit check fails closed for a new question, and history still reads Postgres.

## Deep dive

1. A thousand users send a question at once. Each question is its own row and its own queue message. User A waiting on a GPU does not freeze User B. The queue grows when every replica is busy. Replicas drain it at GPU speed.
2. Two questions land in one conversation. The Kafka key is the conversation id, so the second wait until the first answer is written. The second prompt then includes that answer.
3. The same model serves every user. Replicas are copies of the same weights. The worker puts this conversation's recent rows into this call's prompt. The replica keeps no session. The next user is a different prompt on whichever replica is free.
4. The user switches from a small model to a large one. The conversation row stores the new model. The next question goes to that pool. The prompt is still the same message rows. The answer row stores which model wrote it.
5. The thread is hundreds of turns. The worker sends the summary plus the last few turns. The call stays bounded, and the older rows remain in Postgres for the history GET.
6. The model replica dies mid-reply. The user row is already `PENDING`. The worker retries. The assistant insert uses the same client message id, so a second success does not add a second answer. After the retries, the user row becomes `FAILED`.
7. The client disconnects while tokens are streaming. Generation continues. GET returns `PENDING` until the worker commits `READY`, then the full answer.
8. The agent service or the model pool is down. GET of old messages reads a Postgres replica. A new POST waits, because the `PENDING` row and the outbox need the primary, and the reply needs a replica of the model.
9. The plan allows 20 questions an hour. The Redis counter is incremented before the enqueue. The 21st call is rejected and no GPU work is queued.
