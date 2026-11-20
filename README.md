# Temporary Room Reservation and Scheduling System

A high-concurrency, time-snapped room reservation platform built with **Spring Boot 4**, **MongoDB (replica set transactions)**, and **Angular 21**.

Key features:

- Strict 5-minute time slots
- Atomic multi-room batch bookings
- A train-style waitlist for future slots
- A competitive, non-FIFO claim system for cancelled slots

[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1.2-brightgreen.svg)](https://spring.io/projects/spring-boot)
[![MongoDB](https://img.shields.io/badge/MongoDB-7.0%2B-green.svg)](https://www.mongodb.com/)
[![Angular](https://img.shields.io/badge/Angular-21.2-red.svg)](https://angular.dev/)
[![Java](https://img.shields.io/badge/Java-25-orange.svg)](https://jdk.java.net/)
[![License](https://img.shields.io/badge/License-MIT-blue.svg)](#license)

---

## Table of Contents

1. [Overview](#overview)
2. [Features](#features)
3. [Architecture](#architecture)
4. [Tech Stack](#tech-stack)
5. [Prerequisites](#prerequisites)
6. [Quick Start](#quick-start)
   - [Local Development](#local-development)
   - [Deploying to Render](#deploying-to-render-cloud-hosting)
7. [Seed Data and Credentials](#seed-data-and-credentials)
8. [Running Tests](#running-tests)
9. [API Reference](#api-reference)
10. [License](#license)

---

## Overview

### The Problem

Traditional room reservation systems run into serious problems under concurrent use:

- **Double booking.** Two users clicking "Book" on the same room at the same instant can both receive a confirmation if locking is insufficient.
- **Partial batch failures.** A user who needs three adjacent rooms for a workshop may get two and fail on the third, leaving an unusable booking.
- **Edge-of-interval ambiguity.** Booking a room that is already mid-interval, with seconds remaining, causes confusion and check-in friction.
- **Queue stealing.** When a booked meeting is cancelled, a stranger can grab the freed slot before people who have been waiting for hours can react.

### The Solution

This project addresses each problem with the following design decisions:

1. **Database-enforced ownership.** MongoDB multi-document ACID transactions are combined with partial unique compound indexes, so a slot can never have two confirmed owners.
2. **Train-booking model.** Users booking a future slot are never hit with a dead end. The first user gets `BOOKED` (confirmed). Later users are placed in the queue as `SCHEDULED` (waitlisted).
3. **5-minute time snapping.** All slots align to UTC boundaries (12:00, 12:05, 12:10, and so on). Seconds and milliseconds are zeroed out.
4. **Next-interval grid.** The live grid shows only the upcoming interval, from T(next) to T(next) + 5 minutes. A room that is currently running appears in a separate "My Active Room" card, where the user can leave early.
5. **Non-FIFO atomic claims.** When a future owner cancels more than 10 minutes before the start, a `ClaimRound` opens exclusively for queued `SCHEDULED` users. The first atomic claim wins, other claimants stay on the waitlist, and strangers are rejected with `409 Conflict`.
6. **10-minute freeze.** Cancellations within 10 minutes of a slot's start are rejected, which prevents last-minute schedule churn.

---

## Features

| Feature | Description |
|---|---|
| Redesigned Minimalist UI | Monochromatic Inter typography, sticky pinned header & nav, and smooth scrollable room list sized for desktop/mobile. |
| 42 Conference Rooms | Complete catalog across Floors 1 through 7 and Letters A through F with diverse capacities (2–10 seats) and equipment. |
| Upcoming Grid | Shows room availability for the next 5-minute interval and refreshes automatically. |
| Active Room Panel | Shows a live occupancy countdown for the logged-in user, with an immediate "Leave Room" button. |
| Multi-Room Batching | Reserve up to 5 rooms at once. If any room is contested or unavailable, the whole transaction rolls back. |
| 24-Hour Timeline Explorer | Shows future availability for any room across 288 five-minute intervals, with color-coded ownership badges. |
| Train-Style Waitlisting | Booking an occupied future slot queues you as `SCHEDULED`. |
| Competitive Claiming | When an owner cancels more than 10 minutes before start, queued users compete for the slot. The winner is promoted to `BOOKED` atomically. |
| Stranger Guard | Users who are not in the queue cannot take a slot that has an active claim round. |
| Safe Cancellation | Owners can cancel future slots up to 10 minutes before start. Inside that window, cancellation is locked. |
| Dual Notification Center | Ephemeral `CLAIM_OPPORTUNITY` alerts dispatch to waiting users when slots open; permanent `SCHEDULE_FAILURE` notices record unfulfilled requests at the 10m cutoff. |
| Single-Container Cloud Deploy | Dockerfile and `render.yaml` pre-configured to build Angular + Spring Boot together for 1-click Render hosting. |

---

## Architecture

The system uses a three-tier architecture:

```
[ Angular 21 Client (port 4200) ]
        |
        |  HTTP/REST with session cookie + CSRF header (X-XSRF-TOKEN)
        v
[ Spring Boot 4.1.2 Backend (port 8080) ]
        |
        |  MongoDB multi-document ACID transactions (@Transactional)
        v
[ MongoDB 7.0+ replica set "rs0" (port 27017) ]
        |-- rooms
        |-- users
        |-- reservations      (partial unique compound indexes)
        |-- claim_rounds      (atomic OPEN -> CLAIMED transitions)
        '-- notifications
```

### Reservation and Claim Lifecycle

```mermaid
flowchart TD
    A["User selects room and 5-min slot"] --> B{"Is slot vacant?"}

    B -- "Yes" --> C["Reserve -> Status: BOOKED (Owner)"]
    B -- "No (already held)" --> D["Queue -> Status: SCHEDULED (Waitlist)"]

    C --> E{"Owner cancels > 10m before start?"}
    E -- "Yes" --> F["Open Claim Round (Status: OPEN, 2-min window)"]
    E -- "No (<= 10m)" --> G["Cancellation rejected (10-minute freeze)"]

    F --> H["Queued SCHEDULED users compete to claim"]
    H --> I["First atomic winner promoted to BOOKED"]
    H --> J["Other claimants receive 409 and stay SCHEDULED"]
    H --> K["Strangers attempting direct booking get 409 Conflict"]
```

For sequence diagrams, index filter expressions, transaction isolation details, and the time-snapping formulas, see [ARCHITECTURE.md](ARCHITECTURE.md).

---

## Tech Stack

### Backend

| Area | Technology |
|---|---|
| Language | Java 25 (or JDK 21+ with source compatibility) |
| Framework | Spring Boot 4.1.2 |
| Data access | Spring Data MongoDB (MongoTemplate and transactions) |
| Security | Spring Security 6 (session cookies, CSRF protection, BCrypt hashing) |
| Build tool | Maven 3.9+ (includes the `./mvnw` wrapper) |
| Utilities | Project Lombok |

### Frontend

| Area | Technology |
|---|---|
| Framework | Angular 21 (signals, standalone components, inject-based DI, Vite-powered `@angular/build`) |
| Language | TypeScript 5.9 |
| HTTP client | Angular `provideHttpClient` with automatic XSRF token handling |
| Unit testing | Vitest 4 with jsdom |

### Database

| Area | Technology |
|---|---|
| Database | MongoDB Community Server 7.0+ |
| Topology | Single-node replica set (`rs0`). **Required** for Spring `@Transactional` support. |

---

## Prerequisites

Install the following before running the application:

| Tool | Version | Download | Verify |
|---|---|---|---|
| JDK | 25 (or 21+) | [Oracle JDK](https://www.oracle.com/java/technologies/downloads/) or [Eclipse Temurin](https://adoptium.net/) | `java -version` |
| Node.js and npm | v20.x or v22.x LTS | [nodejs.org](https://nodejs.org/) | `node -v` and `npm -v` |
| MongoDB Community Server | 7.0+ | [MongoDB downloads](https://www.mongodb.com/try/download/community) | `mongod --version` |
| MongoDB Shell (`mongosh`) | Latest | [mongosh downloads](https://www.mongodb.com/try/download/shell) | `mongosh --version` |
| Git | Latest | [git-scm.com](https://git-scm.com/) | `git --version` |

---

## Quick Start

### Step 1: Clone the repository

```bash
git clone https://github.com/RautelaSahil/Ticketing.git
cd Ticketing
```

### Step 2: Start MongoDB as a replica set

> **Important:** The app uses multi-document ACID transactions for atomic multi-room reservations and claim rounds. MongoDB only supports transactions on a replica set, so a standalone `mongod` will not work.

Choose one of the two options below.

#### Option A: Run MongoDB locally

1. Start `mongod` with the replica set name `rs0`.

   Windows (PowerShell):

   ```powershell
   mongod --replSet rs0 --dbpath "C:\data\db"
   ```

   The `C:\data\db` folder must exist. You can use any local folder instead.

   Linux / macOS:

   ```bash
   mkdir -p /data/db
   mongod --replSet rs0 --dbpath /data/db
   ```

2. In a separate terminal, initialize the replica set:

   ```bash
   mongosh --eval "rs.initiate()"
   ```

   Expected output: `{ ok: 1 }`

#### Option B: Run MongoDB with Docker (fastest)

```bash
docker run -d --name mongo-rs -p 27017:27017 mongo:7.0 mongod --replSet rs0 --bind_ip_all
docker exec -it mongo-rs mongosh --eval "rs.initiate()"
```

### Step 3: Start the Spring Boot backend

On startup, the backend creates the collections, builds the partial unique indexes, and seeds the initial rooms and users.

Windows (PowerShell or CMD):

```powershell
.\mvnw.cmd spring-boot:run
```

macOS / Linux:

```bash
./mvnw spring-boot:run
```

The backend runs at `http://localhost:8080`.

### Step 4: Start the Angular frontend

In a new terminal:

```bash
cd frontend
npm install
npm start
```

The frontend runs at `http://localhost:4200`. The dev proxy is preconfigured to forward all `/api/*` calls to `http://localhost:8080`.

### Step 5: Open the app

1. Go to [http://localhost:4200](http://localhost:4200).
2. Log in with one of the seeded accounts (see below).
3. Try reserving a room in the upcoming grid, browsing the 24-hour timeline, joining a waitlist, and testing cancellation claim rounds.

### Step 6: Deploying to Render (Cloud Hosting)

The project includes a production-ready, multi-stage `Dockerfile` and `render.yaml` Blueprint that builds the Angular frontend, embeds the static assets into Spring Boot, and serves everything as a single high-performance Web Service.

1. **Push your code to GitHub**:
   ```bash
   git add .
   git commit -m "deploy: configure Docker and Render Blueprint"
   git push origin main
   ```
2. **Set up MongoDB Atlas (Free M0 Cluster)**:
   - Create a free cluster at [mongodb.com/cloud/atlas](https://www.mongodb.com/cloud/atlas).
   - In **Network Access**, allow access from anywhere (`0.0.0.0/0`).
   - In **Database Access**, create a user and copy the connection string:
     `mongodb+srv://<user>:<password>@cluster0.abcde.mongodb.net/ticketing?retryWrites=true&w=majority`
3. **Deploy on Render**:
   - Go to [dashboard.render.com](https://dashboard.render.com/) and click **New +** → **Blueprint** (or **Web Service** with Docker runtime).
   - Select your repository `RautelaSahil/Ticketing`.
   - Set the `MONGODB_URI` environment variable to your MongoDB Atlas connection string.
   - Click **Apply**. Render will automatically build the multi-stage Docker image and provide a live URL!

---

## Seed Data and Credentials

On first startup, `DataInitializer.java` seeds the database automatically.

### Test users

| Username | Password | Role | Purpose |
|---|---|---|---|
| `alice` | `Password123!` | `ROLE_USER` | Primary test account |
| `bob` | `Password123!` | `ROLE_USER` | Secondary account for concurrency and claim tests |

### Conference rooms (Redesigned Catalog: 42 Rooms)

The room catalog consists of **42 rooms** spanning **Floors 1 through 7** and **Letters A through F** (`1A` to `7F`), seeded automatically by `DataInitializer.java`:

| Room Suffix | Room Function / Type | Capacity | Projector Included |
|---|---|---|---|
| **A** (e.g. 1A, 2A ... 7A) | Small Meeting / Presentation | 4 seats | Yes |
| **B** (e.g. 1B, 2B ... 7B) | Medium Conference Room | 6 seats | No |
| **C** (e.g. 1C, 2C ... 7C) | Focus Pod / 1-on-1 Interview | 2 seats | No |
| **D** (e.g. 1D, 2D ... 7D) | Large Team Collaboration | 8 seats | Yes |
| **E** (e.g. 1E, 2E ... 7E) | Standard Meeting Room | 4 seats | No |
| **F** (e.g. 1F, 2F ... 7F) | Executive Boardroom | 10 seats | Yes |

*Total: 6 rooms per floor × 7 floors = 42 distinct rooms.*

---

## Running Tests

The test suite covers unit logic, MongoDB transaction rollbacks, race conditions, and competitive claim concurrency.

### Backend tests

Runs all 105 Spring Boot unit and multi-threaded integration tests:

```bash
# Windows
.\mvnw.cmd test

# Linux / macOS
./mvnw test
```

Notable test classes:

- `ClaimEngineIntegrationTest`: spawns concurrent threads to simulate simultaneous claims. It asserts exactly one winner and a clean `409 Conflict` for every loser.
- `BatchBookingIntegrationTest`: verifies that a multi-room booking rolls back atomically when one room collides.
- `CancellationServiceTest`: asserts the 10-minute cancellation freeze.

### Frontend tests

Runs the Angular Vitest suite:

```bash
cd frontend
npm test
```

---

## API Reference

All endpoints require authentication (except login) and are prefixed with `/api`.

### Authentication

| Method | Endpoint | Description |
|---|---|---|
| `POST` | `/api/auth/login` | Authenticate with username and password. Returns the user session. |
| `POST` | `/api/auth/logout` | End the session and invalidate the cookie. |
| `GET` | `/api/auth/me` | Get the currently logged-in user's profile. |

### Rooms and grid

| Method | Endpoint | Description |
|---|---|---|
| `GET` | `/api/grid/next` | Get room availability for the upcoming 5-minute interval. |
| `GET` | `/api/rooms/{id}/timeline` | Get the 24-hour timeline of 5-minute slots for a room. |
| `GET` | `/api/rooms/active` | Get the room the user currently occupies. |
| `POST` | `/api/rooms/active/leave` | Vacate the active room immediately (status becomes `CANCELLED`). |

### Bookings and reservations

| Method | Endpoint | Description |
|---|---|---|
| `POST` | `/api/bookings/batch` | Atomically reserve 1 to 5 rooms for the next interval (`BOOKED`). |
| `POST` | `/api/bookings/future` | Train-style booking: returns `BOOKED` if the slot is free, or `SCHEDULED` if it is held. |
| `GET` | `/api/reservations/my` | List the user's upcoming `BOOKED` and `SCHEDULED` reservations. |
| `DELETE` | `/api/reservations/{id}` | Cancel a reservation (more than 10 minutes before start). Opens a claim round if a queue exists. |

### Claims

| Method | Endpoint | Description |
|---|---|---|
| `POST` | `/api/reservations/claim` | Atomically claim an open slot during an active `ClaimRound`. |

### Notifications and inbox

| Method | Endpoint | Description |
|---|---|---|
| `GET` | `/api/notifications/inbox` | List all notifications for the user (newest first) with unread and active-claim counts. |
| `GET` | `/api/notifications/active-claims` | List currently valid, unexpired claim opportunities for the user. |
| `POST` | `/api/notifications/{id}/read` | Mark a specific failure notification as `READ` (with ownership checks). |
| `POST` | `/api/notifications/read-all` | Mark all pending failure notifications as `READ`. |

---

## License

This project is licensed under the MIT License.