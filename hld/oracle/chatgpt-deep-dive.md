# ChatGPT

The conversation lives in Postgres. The model weights are the same on every replica, and the replica forgets the user when the call ends.

```mermaid
flowchart LR
  C[Client] -->|1 question| API[Agent API]
  R[(Redis cache)] -->|2 hit: used and limit| API
  PG[(Postgres)] -->|3 miss: usage row| API
  API -->|4 PENDING and outbox| PG
  PG -->|5 premium or free| K[[Kafka]]
  K --> W[Worker]
  W -->|6 last turns| GPU[Model replicas]
  W -->|7 SSE tokens| C
  W -->|8 READY and tokens_used| PG
  C -->|9 history| API
```

1. The question hits the API, not Redis. The API looks in Redis for a cached copy of this user's budget: tokens used, token limit, and questions used. A hit is only a copy. A miss, including a Redis restart that deleted the key, reads the usage row from Postgres and fills Redis. Nothing is allowed from an empty cache. No tokens left, or no questions left, rejects the question and writes nothing else. When it is allowed, one transaction does a conditional update on that usage row and saves the user message as `PENDING`, with the model, the `client_message_id`, and the outbox. The API returns the message id. The request thread does not wait on the GPU.
2. The outbox is published on the premium topic or the free topic, keyed by the conversation id. One conversation stays in order. Different conversations run at the same time. A worker takes a premium message whenever one is waiting, and a free message only when premium is empty. A few replicas listen only to premium, so a free backlog cannot occupy every GPU.
3. The worker loads this conversation with one indexed read: the last ready turns, plus this `PENDING` question, ordered by message id. A long thread uses the summary on the conversation row plus those last turns. It counts the tokens in that prompt. Over the remaining budget, it does not call the model and marks the message `FAILED`. Under the budget, it calls any free replica of the chosen model. Tokens stream until the answer ends or the remaining budget hits zero. The worker then inserts the assistant message as `READY`, adds the prompt tokens and the completion tokens on the usage row, and refreshes the Redis copy from that row. The same `client_message_id` returns the row that already exists.
4. History is a Postgres read. `PENDING` means the question is saved and the answer is not ready. `READY` is the question and the answer. Old chats still open when the model pool is down. A new answer waits until a replica is free.

The POST returns as soon as the `PENDING` row is saved. The client then opens `GET /v1/messages/{id}/stream` and holds that response. The tokens are Server-Sent Events: one way, server to client. The worker publishes each token, and the gateway writes it on that connection. If the client drops it, generation continues.

A replica answers one reply at a time. A reply of about 10 seconds is about 6 replies a minute on that replica. A thousand replies in flight at once is about a thousand replicas. More API machines hold connections. They do not make one GPU faster.

The same model serves every user. The worker puts this conversation's rows into this call's prompt. The next user is a different prompt on whichever replica is free. Switching models changes the pool on the conversation row. The next question uses that pool, and the answer row stores which model wrote it.

A long thread sends a short summary plus the last few turns. The older rows stay in Postgres for the history read. Two questions in one conversation stay in order because of the Kafka key, so the second prompt includes the first answer.

A replica that dies mid-reply leaves the user row `PENDING`. The worker retries. A second success does not insert a second answer. After the retries, the row becomes `FAILED`. If the client disconnects while tokens are streaming, generation continues, and the history read returns the full answer once it is `READY`.

Redis down skips the cache. The API reads and updates the usage row directly. A new question is rejected only when that Postgres row cannot be updated. History still reads a replica.

`usage(user_id, plan, token_budget, tokens_used, questions_used)`, `conversations(conversation_id, user_id, model, summary)`, `messages(message_id, conversation_id, client_message_id, role, body, status, model)`. Unique `(conversation_id, client_message_id)`. Status moves `PENDING → READY`, or `FAILED`.

## Updated diagram

Redis holds a copy of the usage row. A miss loads that row and fills the key. Every commit that changes tokens used writes the key again, so the next question does not read a stale count.

```mermaid
flowchart TB
  C[Client] -->|1 question| API[Agent API]
  R[(Redis budget)] -->|2 hit: used and limit| API
  PG[(Postgres)] -->|3 miss: usage row| API
  API -->|4 fill the key| R
  API -->|5 usage, PENDING, outbox| PG
  API -->|6 write that usage back| R
  API -->|7 message id| C
  C -->|8 hold the stream| GW[Gateway]
  PG -->|9 premium topic| KP[[Kafka premium]]
  PG -->|10 free topic| KF[[Kafka free]]
  KP --> W[Worker]
  KF --> W
  W -->|11 summary and last turns| PG
  W -->|12 prompt| GPU[Model replicas]
  W -->|13 each token| GW
  GW -->|14 SSE| C
  W -->|15 READY, tokens, new summary| PG
  W -->|16 refresh the budget key| R
```

## Updated steps

1. The question hits the API. Redis is checked for tokens used, the token limit, and questions used. A hit is that copy. A missing key reads the usage row and fills Redis. An empty key allows nothing.
2. No tokens left, or no questions left, rejects the question. Nothing is written. When it is allowed, one transaction adds 1 to `questions_used`, saves the user message as `PENDING`, and writes the outbox. Token totals are not touched. The completion size is not known yet. After that commit the API writes Redis from the row, so the next question sees one fewer question.
3. The POST returns the message id. The client holds `GET /v1/messages/{id}/stream`.
4. The outbox is published on the premium topic or the free topic. The key is the conversation id. A worker takes premium whenever one is waiting, and free only when premium is empty. A few replicas listen only to premium.
5. The worker reads this conversation from Postgres: the summary, the last ready turns, and this `PENDING` question. Over the remaining budget, it marks the message `FAILED` and does not call the model. Under the budget, it calls a free replica of the chosen model.
6. Each token is published to the gateway, and the gateway writes it on the SSE connection. The stream is one way. If the client drops, generation continues. The screen keeps the tokens it already drew.
7. The worker then writes one transaction: the assistant message as `READY` with the full text, the prompt tokens plus the completion tokens added to `tokens_used`, and a new summary on the conversation. This is the only token write. It refreshes the Redis budget key from that usage row.
8. The UI loads the full answer with a history read. `READY` is the question and the answer. The next question in this chat is another Postgres read of the summary and the last ready turns, which now include that answer. The budget for that next question is the Redis key written in step 7, or the usage row when the key is missing.
