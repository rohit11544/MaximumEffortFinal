# Truecaller

One phone number is one row. The lookup is the same shape as a short URL: Redis, then Postgres by that key.

```mermaid
flowchart LR
  U[User] -->|1 contacts permission| APP[Truecaller app]
  APP -->|2 number and saved name| IN[Ingest]
  IN -->|3 one count per name| PG[(Postgres)]
  CALL[Incoming call] -->|4 number stays on the phone| APP
  APP -->|5 GET that number| API[Lookup]
  API -->|6 hit| R[(Redis)]
  API -->|7 miss| PG
  API -->|8 name and spam| APP
```

1. The app uploads the address book only after the contact permission. Each entry is the number, normalized to one international form, and the name that user saved.
2. The same user uploading again does not count twice. The row for a number keeps a count per saved name. The name with the highest count is the one shown, once enough people have saved it. A profile the owner verified replaces that crowd name.
3. The incoming call is seen by the Truecaller app on the device. The phone does not send a webhook. The app asks the lookup with that number.
4. Redis is checked first. A miss reads Postgres by the phone number, fills Redis, and returns. The answer is the display name, the spam count, and the place.
5. A spam mark from a user increments the spam count on that same row. The name and the spam score come back together.

The place comes from the number itself: the country code, then the area or operator prefix. The owner's profile can name a city. It is not taken from where the people who saved the contact live.

`phones(phone PK, display_name, spam_count, country, region)`, `name_counts(phone, name, users)`. The phone number is the primary key. Shard by `hash(phone)` only when one primary cannot hold the reads.
