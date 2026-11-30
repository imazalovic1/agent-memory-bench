---
name: mock-first
description: Always do a mock-profile run before any paid run
metadata:
  type: feedback
---
Before any paid benchmark run, do a run with `SPRING_PROFILES_ACTIVE=mock` first.

**Why:** a broken real run once burned money on empty answers; the mock run catches plumbing bugs for free.

**How to apply:** when the user is about to start a real run, remind them to run the mock profile first.
