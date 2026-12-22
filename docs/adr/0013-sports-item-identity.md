# 0013: A sports event is known by its UID, not by when it starts

**Date:** 2026-10-03
**Status:** Accepted
**Context:** the owner's ruling SP4 in the
[codebase review of 2026-10-03](../superpowers/reviews/2026-10-03-codebase-review.md#owners-rulings-2026-10-03),
built in #189.

## Decision

- **The id of a calendar's event comes from its UID.** `CalendarSchedule` makes it from the calendar's id and a hash
  of the UID. One occurrence of a repeating event adds the place it has in its series (`RECURRENCE-ID`, or the start
  the rule gives it), which stays the same when that occurrence is moved. A kick-off that moves keeps its id, and with
  it the link a household pinned to it.
- **Two cases are still named by their start:** an event without a UID, and one whose UID the calendar gives to
  several events, against RFC 5545. Which of those is which cannot be told any other way.
- **Ids made before this keep working.** They were made from the UID and the start. Each event carries that former id
  as well (`SportsEvent.formerItemId`), and a link pinned under it, or an open page that asks for it, finds the event.
  `pinned.json` is not rewritten.

## Options considered

The ruling left open how old pins keep working: **rewrite them once**, or look them up under both ids. Rewriting would
have to match every pin with an event while both are known, but a calendar is downloaded later than the pins are read,
may be out of reach, and may no longer list the event. A lookup needs none of that.

## Consequences

- A pin made under a former id is found while the event starts when it did at that time. If the kick-off moved since,
  the former id is another one, and the link has to be pinned again; it then stays.
- How an id is made is a promise from now on. Another way to make it needs a former id of its own.
- TheSportsDB's events have ids of their own service and were not affected.
