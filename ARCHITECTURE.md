# System Architecture & Technical Specifications

This document outlines the detailed architecture, domain models, concurrency guarantees, and core workflows of the **Temporary Room Reservation and Scheduling System**.

---

## 1. High-Level System Architecture

The application is structured as a decoupled full-stack system consisting of an Angular 21 reactive single-page application (SPA), a Spring Boot 4.1.2 REST API backend, and a MongoDB 7.0+ document database configured as a replica set (`rs0`) to support multi-document ACID transactions.

```mermaid
flowchart TB
    subgraph Client["Frontend Client (Port 4200)"]
        UI["Angular 21 SPA\n(Signals, Standalone Components)"]
        Proxy["Dev Proxy\n(/api -> localhost:8080)"]
        UI --> Proxy
    end

    subgraph Server["Spring Boot 4.1.2 Backend (Port 8080)"]
        Sec["Spring Security\n(Session Cookie + CSRF)"]
        
        subgraph Controllers["REST Controllers"]
            AuthCtrl["AuthController"]
            GridCtrl["GridController"]
            ActiveCtrl["ActiveRoomController & LeaveController"]
            BookCtrl["BookingController"]
            ClaimCtrl["ClaimController"]
            TimelineCtrl["RoomTimelineController"]
            ResCtrl["MyReservationsController"]
        end

        subgraph Services["Domain & Transactional Services"]
            GridSvc["GridService"]
            ActiveSvc["ActiveRoomService & LeaveService"]
            FutureSvc["FutureBookingService"]
            BatchTxSvc["BatchBookingTransactionalService\n(@Transactional)"]
            CancelSvc["CancelService"]
            ClaimTxSvc["ClaimTransactionalService\n(@Transactional)"]
            TimelineSvc["SlotTimelineService"]
        end

        subgraph ExceptionHandling["Global Exception Translation"]
            GlobalEx["GlobalExceptionHandler\n(Conflict -> 409, BadReq -> 400)"]
        end

        Proxy --> Sec
        Sec --> Controllers
        Controllers --> Services
        Services --> ExceptionHandling
    end

    subgraph Database["Database Tier (Port 27017)"]
        Mongo["MongoDB 7.0+ Replica Set (rs0)\nMulti-Document Transactions & Partial Unique Indexes"]
        
        subgraph Collections["Collections"]
            ColRooms[("rooms")]
            ColUsers[("users")]
            ColReservations[("reservations")]
            ColClaimRounds[("claim_rounds")]
            ColNotifications[("notifications")]
        end
        
        Mongo --- Collections
    end

    Services --> Mongo
```

---

## 2. Temporal Snapping & Interval Arithmetic

All reservations and room availability checks in the system operate on strict **5-minute UTC intervals** (e.g., `12:00:00`, `12:05:00`, `12:10:00`). Fractional seconds and milliseconds are explicitly zeroed.

### 2.1 Snapping Rules
Given an arbitrary timestamp $T$:
1. **Current Slot Start ($T_{\text{slot}}$)**:
   $$\text{floorToInterval}(T, 5\text{ min}) = T - (T_{\text{minute}} \pmod 5)\text{ min} - T_{\text{second}} - T_{\text{nano}}$$
2. **Current Slot End**:
   $$T_{\text{slotEnd}} = T_{\text{slot}} + 5\text{ minutes}$$
3. **Next Interval Start ($T_{\text{next}}$)**:
   $$T_{\text{next}} = T_{\text{slot}} + 5\text{ minutes}$$

### 2.2 Next-Interval Grid Separation
- When querying the **Room Grid** at `12:02:15 UTC`, the grid exclusively visualizes availability for the **upcoming** interval: `12:05:00 UTC – 12:10:00 UTC`.
- The currently running interval (`12:00:00 – 12:05:00`) **cannot** be booked from the grid.
- If a user holds the room during the active interval, it is displayed inside an isolated **"My Active Room"** card with an active countdown and an immediate "Leave Room" option.

---

## 3. Core Workflows & State Transitions

### 3.1 Next-Interval Room Reservation Workflow
A user books one or more rooms for the upcoming 5-minute interval from the live grid.

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant Angular as Angular Grid UI
    participant API as BookingController
    participant Tx as BatchBookingTransactionalService
    participant DB as MongoDB (reservations)

    User->>Angular: Click "Reserve Room 1A"
    Angular->>API: POST /api/bookings/batch {roomIds: ["1A"]}
    API->>Tx: executeBatchBooking(userId, roomIds, nextSlotStart)
    
    activate Tx
    Note over Tx,DB: Multi-Document Transaction Started
    Tx->>DB: Check room validity & user reservation cap
    Tx->>DB: Check active claim rounds (Stranger Guard)
    Tx->>DB: Insert Reservation {status: 'BOOKED', slotStart: T_next}
    
    alt Slot is free
        DB-->>Tx: Success (Document inserted)
        Tx-->>API: Commit Transaction
        API-->>Angular: 200 OK [Reservation Details]
        Angular-->>User: Visual confirmation & refresh grid
    else Slot already taken (Race Condition)
        DB-->>Tx: DuplicateKeyException (uniq_booked_room_slot violated)
        Tx-->>Tx: Rollback Transaction
        Tx-->>API: Translate to ResourceConflictException
        API-->>Angular: 409 Conflict ("Room already booked")
        Angular-->>User: Alert: "Room was just booked by another user"
    end
    deactivate Tx
```

---

### 3.2 Multi-Room Batch Booking (ACID All-or-Nothing)
Users can select up to 5 rooms simultaneously in a single reservation request (e.g., reserving Room 1A, 1B, and 2A for a team).

```mermaid
flowchart TD
    Start["User submits batch request for Rooms [R1, R2, R3]"] --> TxStart["Open MongoDB Transaction Session"]
    TxStart --> CheckMax["Validate batch size <= 5"]
    CheckMax --> CheckCap["Validate user active limit (<= 12 future slots)"]
    CheckCap --> Loop["Iterate each requested room"]
    
    Loop --> StrangerCheck{"Active Claim Round on Slot?"}
    StrangerCheck -- "Yes" --> AbortRound["Throw Conflict: Slot in Claim Round"]
    StrangerCheck -- "No" --> CollideCheck{"Room already BOOKED by someone?"}
    
    CollideCheck -- "No" --> InsertDoc["Insert Reservation (BOOKED)"]
    CollideCheck -- "Yes" --> QueueCheck{"Queue as SCHEDULED allowed?"}
    
    QueueCheck -- "Batch Mode" --> AbortConflict["Throw Conflict: Room already held"]
    InsertDoc --> More{"More rooms in batch?"}
    More -- "Yes" --> Loop
    More -- "No" --> CommitTx["Commit Transaction: ALL Rooms Confirmed"]
    
    AbortRound --> Rollback["Rollback All Insertions (0 rooms booked)"]
    AbortConflict --> Rollback
    Rollback --> ErrResponse["HTTP 409 Conflict returned to caller"]
```

---

### 3.3 Active Occupancy & Early Leave Lifecycle
When a slot starts, the room status shifts from future to active. If the owner finishes early:

```mermaid
sequenceDiagram
    autonumber
    actor Owner
    participant API as LeaveController
    participant Svc as LeaveService
    participant DB as MongoDB

    Owner->>API: POST /api/rooms/active/leave
    API->>Svc: leaveActiveRoom(userId)
    Svc->>DB: findOneAndUpdate({userId, status: 'BOOKED', slotStart <= now < slotEnd})
    
    alt Active booking found
        DB-->>Svc: Updated status to CANCELLED (vacatedAt: now)
        Svc-->>API: 200 OK (Room vacated immediately)
        API-->>Owner: Panel updates: Room released
        Note over DB: No Claim Round is triggered for mid-interval leave!
    else No active booking
        DB-->>Svc: Null / Not found
        Svc-->>API: 404 / 400 No active room to leave
    end
```

---

### 3.4 Train-Style Future Booking & Queueing Engine
Looking ahead across the 24-hour timeline, users can book future 5-minute slots:
- **First Applicant**: Directly receives `BOOKED` status.
- **Subsequent Applicants**: Automatically queued as `SCHEDULED`.
- **Constraint**: A user cannot hold duplicate live records (`BOOKED` or `SCHEDULED`) for the exact same room and slot.

```mermaid
flowchart TD
    Req["Request future slot: Room R at Slot S"] --> Step1{"Is Slot S > 10 min in future?"}
    Step1 -- "No (<= 10 min)" --> ErrFreeze["Reject: 400 Bad Request (Inside 10m freeze)"]
    Step1 -- "Yes" --> Step2{"Is there an active Claim Round?"}
    Step2 -- "Yes" --> ErrRound["Reject: 409 Conflict (Claim Round open for queued users)"]
    Step2 -- "No" --> Step3{"Check existing BOOKED row for (R, S)"}
    
    Step3 -- "No owner exists" --> InsertBooked["Insert Reservation {status: 'BOOKED'}"]
    InsertBooked --> SuccessBooked["Return 200 OK: You own this slot (BOOKED)"]
    
    Step3 -- "Owner already exists" --> InsertScheduled["Insert Reservation {status: 'SCHEDULED'}"]
    InsertScheduled --> SuccessScheduled["Return 200 OK: You are waitlisted (SCHEDULED)"]
    
    InsertBooked -.->|Race Condition| IndexCollision["uniq_booked_room_slot index collision"]
    IndexCollision --> FallbackQueue["Automatically retry insertion as SCHEDULED"]
```

---

### 3.5 Cancellation, 10-Minute Boundary Freeze & Claim Round Trigger

When a user cancels a reservation:
1. **Freeze Rule**: If remaining time until `slotStart` is $\le 10\text{ minutes}$, cancellation is rejected with `400 Bad Request` to guarantee schedule stability.
2. **Cancelling `SCHEDULED`**: The user simply drops out of the waitlist; no claim round is opened.
3. **Cancelling `BOOKED` ($> 10\text{ minutes}$ prior)**:
   - Sets reservation status to `CANCELLED`.
   - Queries `reservations` for all users currently `SCHEDULED` for `(roomId, slotStart)`.
   - If queued users exist $\rightarrow$ **Opens an atomic `ClaimRound`** (`status: OPEN`, `expiresAt: min(now + 2m, slotStart - 10m)`).
   - If queue is empty $\rightarrow$ Room returns to vacant state.

```mermaid
flowchart TD
    CancelReq["User requests Cancel for Reservation ID"] --> CutoffCheck{"Time to slotStart > 10 min?"}
    CutoffCheck -- "No (<= 10 min)" --> RejectFreeze["HTTP 400: Cancellations locked within 10m of start"]
    CutoffCheck -- "Yes" --> ExecCancel["Update status = CANCELLED"]
    
    ExecCancel --> StatusCheck{"Previous status was BOOKED?"}
    StatusCheck -- "No (SCHEDULED)" --> DoneNoRound["Waitlist updated. No round triggered."]
    StatusCheck -- "Yes" --> QueueQuery["Query users with SCHEDULED for this (roomId, slotStart)"]
    
    QueueQuery --> HasQueue{"Queued users > 0?"}
    HasQueue -- "No" --> FreeSlot["Slot is now free for any direct booking"]
    HasQueue -- "Yes" --> CreateRound["Insert ClaimRound {status: 'OPEN', expiresAt: now + 2m}"]
    CreateRound --> ReadyClaim["Claim Round is OPEN. Queued users can compete!"]
```

---

### 3.6 Competitive Allocation & Non-FIFO Claim Engine (Phase 5)

When a claim round opens, all queued users are invited to claim the released slot. **This is deliberately non-FIFO:** the first user to submit an atomic claim wins the slot.

```mermaid
sequenceDiagram
    autonumber
    actor Alice as Queued User (Alice)
    actor Bob as Queued User (Bob)
    actor Stranger as Non-Queued Stranger
    participant API as ClaimController
    participant Tx as ClaimTransactionalService
    participant DB as MongoDB

    Note over API: Claim Round for Room 1A is OPEN (Expires in 2 mins)

    Stranger->>API: POST /api/bookings/future (Direct Reserve)
    API-->>Stranger: 409 Conflict: "Slot is currently under claim by waiting users"

    par Simultaneous Claims
        Alice->>API: POST /api/claims/claim {roomId: "1A", slotStart}
        Bob->>API: POST /api/claims/claim {roomId: "1A", slotStart}
    end

    API->>Tx: Alice: claimSlotTransactional()
    API->>Tx: Bob: claimSlotTransactional()

    activate Tx
    Note over Tx,DB: MongoDB Multi-Document ACID Transaction
    Tx->>DB: Alice: findAndModify ClaimRound OPEN -> CLAIMED
    DB-->>Tx: ClaimRound secured by Alice!
    Tx->>DB: Alice: Promote SCHEDULED -> BOOKED
    DB-->>Tx: Success (uniq_booked_room_slot satisfied)
    Tx-->>API: 200 OK: Alice promoted to BOOKED
    API-->>Alice: 200 OK: You won the room!

    Note over Tx,DB: Bob's Transaction executes
    Tx->>DB: Bob: find ClaimRound (status now CLAIMED, not OPEN)
    DB-->>Tx: Round no longer open / WriteConflict
    Tx-->>Tx: Rollback
    Tx-->>API: ResourceConflictException: "Already claimed by another user"
    API-->>Bob: 409 Conflict: Alice won; you remain SCHEDULED
    deactivate Tx
```

#### Key Claim Engine Invariants:
1. **Single-Winner Guarantee**: Enforced doubly by:
   - Atomic conditional round status transition: `status: 'OPEN' -> 'CLAIMED'`.
   - Partial unique database index on `reservations`: `{ roomId: 1, slotStart: 1 }` where `status = 'BOOKED'`.
2. **Stranger Guard**: The reservation endpoint explicitly checks `claimRoundRepository.findByRoomIdAndSlotStartAndStatus(roomId, slotStart, OPEN)` before allowing direct bookings.
3. **Cascading Claims**: If the winning claimant later cancels (while still $> 10$ minutes before start), a brand-new `ClaimRound` opens with a new `roundId` for the remaining waitlisted users.

---

## 4. Database Schema & Index Specifications

### 4.1 Collection: `rooms`
```json
{
  "_id": "6729a1b2c3d4e5f6a7b8c9d0",
  "roomNumber": "1A",
  "capacity": 4,
  "metadata": {
    "floor": 1,
    "hasProjector": true
  },
  "active": true
}
```
* **Catalog Structure**: 42 rooms spanning Floors 1–7 and Suffixes A–F (Capacities: A: 4 seats with projector, B: 6 seats, C: 2 seats, D: 8 seats with projector, E: 4 seats, F: 10 seats with projector).
* **Indexes**:
  - `_id_`: Default MongoDB primary key.
  - `roomNumber`: Unique index `{ roomNumber: 1 }`.

---

### 4.2 Collection: `users`
```json
{
  "_id": "6729a1b2c3d4e5f6a7b8c9d1",
  "username": "alice",
  "profileName": "ALICE",
  "passwordHash": "$2a$10$wK1m...",
  "roles": ["ROLE_USER"],
  "createdAt": "2026-11-15T10:00:00Z"
}
```
* **Indexes**:
  - `username`: Unique index `{ username: 1 }`.

---

### 4.3 Collection: `reservations`
```json
{
  "_id": "6729a1b2c3d4e5f6a7b8c9d2",
  "roomId": "6729a1b2c3d4e5f6a7b8c9d0",
  "userId": "6729a1b2c3d4e5f6a7b8c9d1",
  "slotStart": "2026-11-15T12:05:00Z",
  "slotEnd": "2026-11-15T12:10:00Z",
  "status": "BOOKED",
  "createdAt": "2026-11-15T11:45:10Z",
  "updatedAt": "2026-11-15T11:45:10Z",
  "version": 0
}
```
* **Crucial Indexes & Partial Filters**:
  1. `uniq_booked_room_slot`:
     - Definition: `{ roomId: 1, slotStart: 1 }`
     - Unique: `true`
     - PartialFilterExpression: `{ status: "BOOKED" }`
     - *Guarantee: Never allows two simultaneous confirmed owners for the same room and slot.*
  2. `uniq_user_room_slot_live`:
     - Definition: `{ roomId: 1, slotStart: 1, userId: 1 }`
     - Unique: `true`
     - PartialFilterExpression: `{ status: { $in: ["BOOKED", "SCHEDULED"] } }`
     - *Guarantee: Prevents any user from holding multiple active bookings or waitlist entries for the exact same slot.*
  3. `idx_slot_status`: `{ slotStart: 1, status: 1 }` (optimizes grid lookups).
  4. `idx_user_status_slot`: `{ userId: 1, status: 1, slotStart: 1 }` (optimizes "My Reservations" and active room queries).
  5. `idx_room_slot`: `{ roomId: 1, slotStart: 1 }` (optimizes 24-hour timeline range queries).
  6. `idx_user_slot_status`: `{ userId: 1, slotStart: 1, status: 1 }` (optimizes user booking cap checks).

---

### 4.4 Collection: `claim_rounds`
```json
{
  "_id": "6729a1b2c3d4e5f6a7b8c9d3",
  "roomId": "6729a1b2c3d4e5f6a7b8c9d0",
  "slotStart": "2026-11-15T14:30:00Z",
  "status": "OPEN",
  "winnerUserId": null,
  "createdAt": "2026-11-15T14:00:00Z",
  "expiresAt": "2026-11-15T14:02:00Z",
  "version": 0
}
```
* **Indexes**:
  1. `uniq_open_round_room_slot`:
     - Definition: `{ roomId: 1, slotStart: 1 }`
     - Unique: `true`
     - PartialFilterExpression: `{ status: "OPEN" }`
     - *Guarantee: Enforces that at most one claim round can be active for a given room and slot at any time.*
  2. `idx_round_room_slot_status`: `{ roomId: 1, slotStart: 1, status: 1 }`

---

### 4.5 Collection: `notifications`
```json
{
  "_id": "6729a1b2c3d4e5f6a7b8c9d4",
  "userId": "6729a1b2c3d4e5f6a7b8c9d1",
  "roomId": "6729a1b2c3d4e5f6a7b8c9d0",
  "slotStart": "2026-11-15T14:30:00Z",
  "type": "CLAIM_OPPORTUNITY",
  "status": "PENDING",
  "roundId": "6729a1b2c3d4e5f6a7b8c9d3",
  "createdAt": "2026-11-15T14:00:00Z",
  "expiresAt": "2026-11-15T14:02:00Z"
}
```

---

## 5. Security & Session Management

- **Authentication**: HTTP Session-based authentication via Spring Security with standard JSESSIONID cookies.
- **Custom `UserPrincipal`**: Injected directly into the SecurityContext upon successful login, packing `userId`, `username`, and `authorities`. Every controller reads the authenticated user directly from the session without executing secondary MongoDB user lookups.
- **CSRF Protection**: Stateful `CookieCsrfTokenRepository` with `HttpOnly = false` on the cookie so Angular's `HttpClientXsrfModule` automatically reads and attaches the `X-XSRF-TOKEN` header on mutating requests (`POST`, `PUT`, `DELETE`).
- **Global Error Handling**: `GlobalExceptionHandler` intercepts domain exceptions (`ResourceConflictException`, `BadRequestException`, `ResourceNotFoundException`, `DataIntegrityViolationException`) and maps them to clean, predictable JSON responses with standard HTTP status codes (`400`, `401`, `403`, `404`, `409`, `500`).

---

## 6. Production & Cloud Deployment Architecture (Render)

For containerized cloud deployment on **Render**, the application uses a unified single-service architecture where Spring Boot embeds and serves the Angular 19 SPA from a single port.

```mermaid
flowchart LR
    Client["Browser Client"] -- "GET / or /login" --> Render["Render Web Service (Port 10000 / $PORT)"]
    Client -- "POST /api/*" --> Render
    
    subgraph Container["Unified Docker Container (Eclipse Temurin JRE 21)"]
        direction TB
        Static["Embedded Angular Static Assets\n(classpath:/static/)"]
        MvcConfig["SpaWebMvcConfig\n(PathResourceResolver)"]
        Controllers["Spring Boot REST Controllers\n(/api/**)"]
        
        Render --> MvcConfig
        MvcConfig -- "API Request" --> Controllers
        MvcConfig -- "Asset or SPA Route" --> Static
    end
    
    Controllers -- "Transactions & Queries" --> Atlas[("MongoDB Atlas (Replica Set)\n$MONGODB_URI")]
```

### 6.1 Multi-Stage Dockerfile Lifecycle
1. **Stage 1 (`node:20-alpine`)**: Runs `npm ci && npm run build` inside `frontend/` to produce optimized production bundle files in `dist/frontend/browser`.
2. **Stage 2 (`maven:3.9.9-eclipse-temurin-21-alpine`)**: Copies the compiled Angular output directly into `src/main/resources/static/`, builds the Spring Boot `.jar` via `mvn clean package -DskipTests`.
3. **Stage 3 (`eclipse-temurin:21-jre-alpine`)**: Packages only the executable JAR on a minimal Alpine runtime image (~180MB total size).

### 6.2 Key Production Advantages
- **Zero CORS**: Because the frontend and backend are hosted on the identical origin, all relative `/api/...` calls succeed with zero cross-origin configuration or reverse proxy overhead.
- **Client Route Fallback (`SpaWebMvcConfig`)**: Direct browser reloads on non-root SPA routes (e.g., `/dashboard`, `/timeline`, `/inbox`) are automatically resolved to `/static/index.html` while preserving 404 behavior for `/api/**`.
- **Dynamic Port & Mongo Config**: Binds dynamically to Render's `${PORT}` and uses `${MONGODB_URI}` for MongoDB Atlas replica sets.
