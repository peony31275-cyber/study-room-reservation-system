# Demo guide

A script for demonstrating the system on your own machine, in about 15 minutes: first as a student, then as
an administrator. It uses the local [Docker deployment](deployment.md) with the demo dataset. There's no public
demo: everything below runs on `127.0.0.1`.

## Before the demo

1. **Start the deployment** ([README, Quick start](../README.md#quick-start-with-docker)), and
   **load the demo data** ([deployment guide, Demo data](deployment.md#demo-data)): 10 rooms with 120 seats on
   three floors, the administrator `admin@example.test`, and the students `student01@example.test` to
   `student10@example.test`, all with the password you chose. It has no reservations: the demo creates them.
2. **Mind the clock.** Bookings must fall within a room's opening hours, in the library's time zone
   (America/Los_Angeles; the app shows every time in it, marked PST or PDT, whatever the browser's zone). The
   demo rooms open between 7:30 and 9:00 AM and close between 9:00 and 11:00 PM library time. The check-in
   step needs a reservation starting within about the next 30 minutes, so schedule the demo during opening
   hours.
3. **Use separate tabs.** Each tab keeps its own session in memory (a reload signs it out), so one tab can be
   the student and another the administrator. The version-conflict step needs two administrator tabs.

The rules the backend enforces, and the app explains when it refuses something:

| Rule | Value |
|---|---|
| Start and end times | On the 30-minute grid (:00 or :30), within the room's opening hours |
| Length | Up to 4 hours |
| How far ahead | From now to 7 days ahead |
| Reservations in effect per student | At most 3 (confirmed or checked in, not yet ended) |
| Cancellation by the student | Until 15 minutes before the start |
| Cancellation by an administrator | Any confirmed reservation that hasn't ended, with an optional reason |
| Check-in | From 15 minutes before the start to 15 minutes after it |
| No check-in | The reservation becomes a no-show once the check-in window has closed (the job runs every minute), and the seat is free again |

## Student

1. **Registration and login.** Open http://127.0.0.1:8088 and choose *Create a student account*: full name,
   email, password (8 to 72 bytes) and its confirmation, then *Create account*; the new account is signed in.
   Sign out, and sign in again. For the rest, either account works (`student01@example.test` is Ava Thompson).
2. **Browse rooms.** *Browse rooms* lists the 10 active rooms, 10 per page by default.
3. **Filter rooms.** *Room type: Quiet study* leaves Q01 to Q04. Then try *Group study* with the *Projector*
   amenity (the Birch Project Room and the Willow Seminar Room), or *At least this many seats: 16* (Q01 to
   Q03). The filters live in the URL, so a reload or a shared link keeps them.
4. **Select a time interval.** Open the *Main Quiet Reading Room* (Q01) with *View seats*. Pick a date
   (*Tomorrow*), a start (*10:00 AM*) and a length (*1 hour*). Every time is library time.
5. **View available seats.** The seat map shows which of the 20 seats are free for that interval, and which
   have a power outlet or sit by a window.
6. **Create a reservation.** Choose seat A1, *Book seat A1*, then *Confirm booking*. The reservation is
   confirmed. Book a second one the same way (seat A2, *2:00 PM*): it will serve the administrator's part.
7. **View reservation history.** The *Dashboard* shows the upcoming reservations and "2 of 3 reservations in
   use". *My reservations* has *Upcoming*, *Past & cancelled* and *All*.
8. **Cancel a reservation.** Open the 10:00 AM reservation: the page explains until when it can be cancelled
   and when check-in opens. *Cancel reservation*, and confirm. It moves to *Past & cancelled*, and its seat is
   free again at once.
9. **Check in during a valid window.** Book the next half-hour slot of a room that's open now: a start can't
   be in the past, so the earliest is the next :00 or :30. Open the reservation: from 15 minutes before its
   start, *Check in* is available; until then, the page says when check-in opens. After checking in, the
   status is *Checked in*, and the reservation can no longer be cancelled. (This booking counts toward the
   quota of 3 until it ends.)

## Administrator

1. **Log in as ADMIN.** Sign in as `admin@example.test`: the app opens the admin area. (The role comes from
   the server; a student who opens `/admin` is sent back to the student app, and every admin endpoint
   refuses students with 403.)
2. **View the dashboard.** *Overview*: rooms (10 active), seats in service (120), reservations in effect and
   today, and every reservation by status: the student's bookings and cancellation are there.
3. **Create and edit rooms.** *Add a room*: a code (for example `DEMO-1`), a name, a floor, a type, opening
   hours and amenities; leave *Active* unchecked, so students don't see it before it has seats. *Create room*.
   Then *Edit details*, change the name, and save: the room's version goes up by one.
4. **Add and modify seats.** On the new room's page, *Add seats*: as a numbered row with prefix `A`, from 1 to
   4. Then edit one seat (its power outlet or window flag), and retire another: retired seats are kept, never
   deleted, and can be reinstated.
5. **Activate and deactivate rooms.** *Activate room*: students now see `DEMO-1` (check in the student tab).
   *Deactivate room* takes it out of service again. Now open Q01 and try *Deactivate room*: it's refused,
   because the student's 2:00 PM reservation is in effect there; nothing changes, and nothing is cancelled
   automatically. The page links to the reservations that block it.
6. **View reservations.** *Reservations*: every student's reservations, with filters by status, room, seat
   and time, and each row's details.
7. **Cancel eligible reservations.** On the student's 2:00 PM reservation, *Cancel*, give a reason (for example
   "Room closed for maintenance"), and *Cancel reservation*. In the student's tab, the reservation's page now
   says it was cancelled "by the library", and gives the reason. Only confirmed reservations that haven't ended
   offer *Cancel*: a checked-in, completed or no-show one doesn't (the API would answer 409
   `RESERVATION_NOT_CANCELLABLE`).
8. **Demonstrate a version conflict.** Open the same room's *Edit details* in two administrator tabs. Save a
   change in the first. Then change something else in the second and save: the server answers 409
   `OPTIMISTIC_LOCK_CONFLICT`, and the form says *This room changed while you were editing*, which version is
   current and which fields changed. Nothing was overwritten; *Load the latest version* replaces the form with
   the current values.

## Afterwards

The demo's rooms, seats and reservations stay in the deployment's database (nothing is ever deleted through
the API; cancelled reservations remain as history). To start over with an empty database, take the deployment
down and remove its volume, as described in
[Troubleshooting the deployment](deployment.md#troubleshooting-the-deployment); that deletes this deployment's
data only, never the development database's.
