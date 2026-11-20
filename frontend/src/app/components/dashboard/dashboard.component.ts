import { Component, OnInit, OnDestroy, inject, signal, computed, HostListener } from '@angular/core';
import { CommonModule } from '@angular/common';
import { Router } from '@angular/router';
import { forkJoin } from 'rxjs';
import { AuthService } from '../../services/auth.service';
import { RoomService } from '../../services/room.service';
import {
  ActiveReservation,
  FutureReservationSummary,
  NotificationItem,
  RoomGridItem,
  SlotAction,
  SlotTimelineItem,
  SlotTimelineResponse,
} from '../../models/app.models';

export interface TimelineCellInfo {
  roomId: string;
  roomNumber: string;
  slotStart: string;
  slotEnd: string;
  visualState: 'free' | 'booked' | 'waitlist' | 'yours' | 'closed';
  detailText: string;
  actionButtonText: string | null;
  rawSlot?: SlotTimelineItem;
}

export interface TimelineMatrixRow {
  roomId: string;
  roomNumber: string;
  cells: TimelineCellInfo[];
}

interface HourlySlotGroup {
  hourLabel: string;
  slots: SlotTimelineItem[];
}

@Component({
  selector: 'app-dashboard',
  standalone: true,
  imports: [CommonModule],
  template: `
    <div class="app-layout">
      <!-- Top Pinned Header -->
      <div class="sticky-header">
        <div class="wrap">
          <header class="app-header">
            <span class="logo">Rooms</span>
            <div class="me">
              <button id="meBtn" (click)="toggleAccountMenu()" [attr.aria-expanded]="accountMenuOpen()">
                {{ authService.currentUser()?.profileName || authService.currentUser()?.username || 'Account' }}
              </button>
              @if (accountMenuOpen()) {
                <div class="pop">
                  <p>
                    {{ authService.currentUser()?.profileName }}<br>
                    <span class="faint">@{{ authService.currentUser()?.username }}</span>
                  </p>
                  <button (click)="onLogout()">Log out</button>
                </div>
              }
            </div>
          </header>

          <!-- Navigation Tabs -->
          <nav class="app-nav" role="tablist">
            <button
              role="tab"
              [attr.aria-selected]="activeTab() === 'next-interval'"
              (click)="switchTab('next-interval')"
            >
              Book
            </button>
            <button
              role="tab"
              [attr.aria-selected]="activeTab() === 'timeline'"
              (click)="switchTab('timeline')"
            >
              Timeline
            </button>
            <button
              role="tab"
              [attr.aria-selected]="activeTab() === 'my-bookings'"
              (click)="switchTab('my-bookings')"
            >
              Reservations@if (myUpcomingReservations().length > 0) {<span class="badge">{{ myUpcomingReservations().length }}</span>}
            </button>
            <button
              role="tab"
              [attr.aria-selected]="activeTab() === 'inbox'"
              (click)="switchTab('inbox')"
            >
              Inbox@if (unreadNotificationCount() > 0) {<span class="badge">{{ unreadNotificationCount() }}</span>}
            </button>
          </nav>

          <!-- Global Presence Strip: shown on every tab while in a room -->
          @if (activeReservations().length > 0) {
            <div class="presence">
              <span>In Room {{ activeReservations()[0].roomNumber }} until <span class="n">{{ activeReservations()[0].slotEnd | date:'HH:mm' }}</span></span>
              <button class="link" (click)="openLeaveModal(activeReservations()[0])">Leave</button>
            </div>
          }
        </div>
      </div>

      <!-- Scrollable Main Content -->
      <main class="app-main">
        <div class="wrap">
          <!-- Toast / Alerts -->
        @if (notificationMessage()) {
          <div class="notice" [class.error]="notificationType() === 'error'">
            <div>
              <span>{{ notificationMessage() }}</span>
              @if (unavailableRoomsList().length > 0) {
                <div class="faint" style="margin-top: 4px; font-size: 13px;">
                  Unavailable: {{ unavailableRoomsList().join(', ') }}
                </div>
              }
            </div>
            <button class="link" (click)="clearNotification()">Dismiss</button>
          </div>
        }

        <!-- ========================================== -->
        <!-- TAB 1: NEXT INTERVAL (BOOK)                -->
        <!-- ========================================== -->
        @if (activeTab() === 'next-interval') {
          <section>
            <h1 class="page-title">{{ slotStart() | date:'HH:mm' }}–{{ slotEnd() | date:'HH:mm' }}</h1>
            <p class="lead mid">Booking closes in <span class="n">{{ formatRemaining(secondsUntilFlip()) }}</span></p>

            <div class="list">
              @for (room of rooms(); track room.roomId) {
                <button
                  class="row room"
                  type="button"
                  [attr.aria-pressed]="isSelected(room.roomId)"
                  [disabled]="room.occupied || room.yours || actionLoading()"
                  (click)="toggleRoomSelection(room)"
                >
                  <span class="l">
                    <span class="dot"></span>
                    <span>
                      <span class="t">Room {{ room.roomNumber }}</span><br>
                      <span class="s">
                        @if (room.occupied || room.yours) {
                          Booked
                        } @else {
                          {{ room.capacity }} people · Floor {{ room.metadata?.floor || 1 }}{{ room.metadata?.hasProjector ? ' · Projector' : '' }}
                        }
                      </span>
                    </span>
                  </span>
                </button>
              }
            </div>
          </section>
        }

        <!-- ========================================== -->
        <!-- TAB 2: TIMELINE                            -->
        <!-- ========================================== -->
        @if (activeTab() === 'timeline') {
          <section>
            <div class="top-row">
              <h1 class="page-title">Next 24 hours</h1>
              <div class="pager">
                <button type="button" (click)="prevTimelineHour()" [disabled]="timelineHourOffset() <= 0" aria-label="Previous hour">←</button>
                <span class="n">{{ currentTimelineHourLabel() }}</span>
                <button type="button" (click)="nextTimelineHour()" [disabled]="timelineHourOffset() >= 23" aria-label="Next hour">→</button>
              </div>
            </div>

            <div class="scroll">
              <div class="mx">
                <span></span>
                @for (th of currentTimelineHourHeaders(); track $index) {
                  <span class="th n">{{ th }}</span>
                }
                @for (row of timelineMatrixRows(); track row.roomId) {
                  <span class="rn">Room {{ row.roomNumber }}</span>
                  @for (cell of row.cells; track cell.slotStart) {
                    <button
                      class="c"
                      [class.booked]="cell.visualState === 'booked'"
                      [class.waitlist]="cell.visualState === 'waitlist'"
                      [class.yours]="cell.visualState === 'yours'"
                      [class.closed]="cell.visualState === 'closed'"
                      [attr.aria-pressed]="selectedTimelineCell()?.roomId === row.roomId && selectedTimelineCell()?.slotStart === cell.slotStart"
                      [disabled]="cell.visualState === 'closed' || actionLoading()"
                      (click)="selectTimelineCell(row, cell)"
                      [attr.aria-label]="'Room ' + row.roomNumber + ' ' + (cell.slotStart | date:'HH:mm') + ' ' + cell.visualState"
                    ></button>
                  }
                }
              </div>
            </div>

            <div class="key">
              <span><i></i>Free</span>
              <span><i style="background:var(--ink);border-color:var(--ink)"></i>Booked</span>
              <span><i style="border-style:dashed;border-color:var(--faint);background:repeating-linear-gradient(135deg,transparent 0 3px,var(--faint) 3px 4px)"></i>Waitlisted</span>
              <span><i style="border:2px solid var(--ink)"></i>Yours</span>
              <span title="Starts in under 10 minutes"><i style="background:var(--fill);border-color:var(--fill)"></i>Closed</span>
            </div>

            @if (selectedTimelineCell(); as cell) {
              <div class="detail">
                <span>
                  <b>Room {{ cell.roomNumber }}</b>
                  <span class="n mid"> {{ cell.slotStart | date:'HH:mm' }}–{{ cell.slotEnd | date:'HH:mm' }}</span>
                  <span class="mid"> · {{ cell.detailText }}</span>
                </span>
                @if (cell.actionButtonText) {
                  <button class="btn solid" (click)="executeTimelineCellAction(cell)" [disabled]="actionLoading()">
                    {{ cell.actionButtonText }}
                  </button>
                }
              </div>
            }
          </section>
        }

        <!-- ========================================== -->
        <!-- TAB 3: RESERVATIONS                        -->
        <!-- ========================================== -->
        @if (activeTab() === 'my-bookings') {
          <section data-panel="mine">
            <div class="top-row">
              <h1 class="page-title">Reservations</h1>
              <span class="mid n">{{ myUpcomingReservations().length }} of 12 used</span>
            </div>

            @if (bookedReservations().length > 0) {
              <h2 style="margin-top:28px">Booked</h2>
              <div class="list">
                @for (res of bookedReservations(); track res.reservationId) {
                  <div class="row">
                    <div>
                      <div class="t">Room {{ res.roomNumber }}</div>
                      <div class="s n">
                        {{ formatReservationTime(res) }} · {{ res.cancellable ? ('Cancel until ' + (res.cancellationDeadline | date:'shortTime')) : 'Cancel window closed' }}
                      </div>
                    </div>
                    <button
                      class="btn"
                      [disabled]="!res.cancellable || actionLoading()"
                      [title]="!res.cancellable ? 'Cannot cancel within 10 minutes of start' : ''"
                      (click)="openCancelModal(res)"
                    >
                      Cancel
                    </button>
                  </div>
                }
              </div>
            }

            @if (waitlistedReservations().length > 0) {
              <h2 style="margin-top:28px">Waitlisted</h2>
              <div class="list">
                @for (res of waitlistedReservations(); track res.reservationId) {
                  <div class="row">
                    <div>
                      <div class="t">Room {{ res.roomNumber }}</div>
                      <div class="s n">{{ formatReservationTime(res) }}</div>
                    </div>
                    <div style="display:flex; gap:8px;">
                      @if (res.claimable) {
                        <button
                          class="btn solid"
                          (click)="openClaimModal(res.roomId, res.roomNumber, res.slotStart, res.claimDeadline)"
                          [disabled]="actionLoading()"
                        >
                          Claim
                        </button>
                      }
                      <button
                        class="btn"
                        [disabled]="!res.cancellable || actionLoading()"
                        (click)="openCancelModal(res)"
                      >
                        Leave waitlist
                      </button>
                    </div>
                  </div>
                }
              </div>
            }

            @if (myUpcomingReservations().length === 0) {
              <p class="mid" style="margin-top:28px">No upcoming reservations or waitlist entries.</p>
            }
          </section>
        }

        <!-- ========================================== -->
        <!-- TAB 4: INBOX & CLAIMS                      -->
        <!-- ========================================== -->
        @if (activeTab() === 'inbox') {
          <section data-panel="inbox">
            <div class="top-row">
              <h1 class="page-title">Inbox</h1>
              <div>
                @if (unreadFailureCount() > 0) {
                  <button class="link" style="margin-right:12px" (click)="markAllRead()" [disabled]="actionLoading()">Mark all read</button>
                }
                <span class="faint">Updates every few seconds</span>
              </div>
            </div>

            <!-- Active claim alert box -->
            @for (claim of activeClaims(); track claim.id) {
              <div class="claim" style="margin-top:28px">
                <div>
                  <div class="t">Room {{ claim.roomNumber }} is free at {{ claim.slotStart | date:'HH:mm' }}</div>
                  <div class="s mid n">Claim it within {{ getClaimCountdown(claim.expiresAt) }}</div>
                </div>
                <button
                  class="btn solid"
                  [disabled]="actionLoading() || isClaimExpired(claim.expiresAt)"
                  (click)="openClaimModal(claim.roomId, claim.roomNumber, claim.slotStart, claim.expiresAt)"
                >
                  Claim
                </button>
              </div>
            }

            <!-- Notification history list -->
            <div class="list" style="margin-top:28px">
              @for (notif of historyNotifications(); track notif.id) {
                <div class="row" [class.unread]="notif.type === 'SCHEDULE_FAILURE' && !notif.isRead">
                  <div>
                    <div class="t">
                      @if (notif.type === 'CLAIM_OPPORTUNITY') {
                        @if (notif.status === 'CLAIMED') {
                          You got Room {{ notif.roomNumber }} for {{ notif.slotStart | date:'HH:mm' }}
                        } @else if (notif.status === 'EXPIRED') {
                          Claim opportunity ended for Room {{ notif.roomNumber }} at {{ notif.slotStart | date:'HH:mm' }}
                        } @else {
                          Claim opportunity for Room {{ notif.roomNumber }} at {{ notif.slotStart | date:'HH:mm' }}
                        }
                      } @else {
                        You didn't get Room {{ notif.roomNumber }} for {{ formatNotifTime(notif.slotStart) }}
                      }
                    </div>
                    <div class="s">{{ formatNotifRelative(notif.createdAt) }}</div>
                  </div>
                  @if (notif.type === 'SCHEDULE_FAILURE' && !notif.isRead) {
                    <button class="link" (click)="markAsRead(notif.id)" [disabled]="actionLoading()">Mark read</button>
                  }
                </div>
              }
              @if (activeClaims().length === 0 && historyNotifications().length === 0) {
                <p class="mid" style="margin-top:28px">No notifications.</p>
              }
            </div>
          </section>
        }
        </div>
      </main>
    </div>

    <!-- Sticky Bottom Bar for Multi-Room Selection -->
    <div class="bar" [hidden]="activeTab() !== 'next-interval' || selectedRoomIds().length === 0">
      <div class="wrap">
        <span><span class="n">{{ selectedRoomIds().length }}</span> of {{ maxRoomsPerRequest() }} selected</span>
        <button class="btn solid" (click)="openBatchModal()" [disabled]="actionLoading()">Book rooms</button>
      </div>
    </div>

    <!-- Confirmation Modal: Batch Booking (All-or-Nothing) -->
    @if (pendingBatchModal()) {
      <div class="minimal-modal-backdrop" (click)="closeBatchModal()">
        <div class="minimal-modal-card" (click)="$event.stopPropagation()">
          <h2>Book {{ selectedRoomIds().length }} Room{{ selectedRoomIds().length > 1 ? 's' : '' }}?</h2>
          <p class="mid">
            Next interval {{ slotStart() | date:'HH:mm' }}–{{ slotEnd() | date:'HH:mm' }}. All selected rooms will be booked together in one atomic request.
          </p>
          <div class="dialog-actions">
            <button class="btn" (click)="closeBatchModal()" [disabled]="actionLoading()">Cancel</button>
            <button class="btn solid" (click)="confirmBatchBooking()" [disabled]="actionLoading()">
              {{ actionLoading() ? 'Booking...' : 'Book rooms' }}
            </button>
          </div>
        </div>
      </div>
    }

      <!-- Confirmation Modal: Future Booking / Queue Joining -->
      @if (pendingFutureBookModal(); as modal) {
        <div class="minimal-modal-backdrop" (click)="closeFutureBookModal()">
          <div class="minimal-modal-card" (click)="$event.stopPropagation()">
            <h2>{{ modal.slot.action === 'BOOK' ? 'Book Room ' + modal.roomNumber : 'Join waitlist for Room ' + modal.roomNumber }}?</h2>
            <p class="mid">
              {{ modal.slot.slotStart | date:'mediumDate' }} at {{ modal.slot.slotStart | date:'HH:mm' }}–{{ modal.slot.slotEnd | date:'HH:mm' }}.
            </p>
            <div class="dialog-actions">
              <button class="btn" (click)="closeFutureBookModal()" [disabled]="actionLoading()">Cancel</button>
              <button class="btn solid" (click)="confirmFutureBook()" [disabled]="actionLoading()">
                {{ actionLoading() ? 'Confirming...' : (modal.slot.action === 'BOOK' ? 'Book' : 'Join waitlist') }}
              </button>
            </div>
          </div>
        </div>
      }

      <!-- Confirmation Modal: Cancel Reservation / Leave Waitlist -->
      @if (pendingCancelReservation(); as res) {
        <div class="minimal-modal-backdrop" (click)="closeCancelModal()">
          <div class="minimal-modal-card" (click)="$event.stopPropagation()">
            <h2>{{ res.status === 'SCHEDULED' ? 'Leave waitlist for Room ' + res.roomNumber : 'Cancel Room ' + res.roomNumber }}?</h2>
            <p class="mid">
              {{ formatReservationTime(res) }}. {{ res.status === 'SCHEDULED' ? 'You will be removed from the waitlist.' : 'The room goes to the next person on the waitlist.' }}
            </p>
            <div class="dialog-actions">
              <button class="btn" (click)="closeCancelModal()" [disabled]="actionLoading()">
                {{ res.status === 'SCHEDULED' ? 'Stay on list' : 'Keep it' }}
              </button>
              <button class="btn solid" (click)="confirmCancel()" [disabled]="actionLoading()">
                {{ actionLoading() ? 'Updating...' : (res.status === 'SCHEDULED' ? 'Leave waitlist' : 'Cancel reservation') }}
              </button>
            </div>
          </div>
        </div>
      }

      <!-- Confirmation Modal: Leave Active Room -->
      @if (pendingLeaveReservation(); as res) {
        <div class="minimal-modal-backdrop" (click)="closeLeaveModal()">
          <div class="minimal-modal-card" (click)="$event.stopPropagation()">
            <h2>Leave Room {{ res.roomNumber }}?</h2>
            <p class="mid">
              Slot {{ res.slotStart | date:'HH:mm' }}–{{ res.slotEnd | date:'HH:mm' }}. Leaving frees the room immediately for others.
            </p>
            <div class="dialog-actions">
              <button class="btn" (click)="closeLeaveModal()" [disabled]="actionLoading()">Stay</button>
              <button class="btn solid" (click)="confirmLeave()" [disabled]="actionLoading()">
                {{ actionLoading() ? 'Leaving...' : 'Leave room' }}
              </button>
            </div>
          </div>
        </div>
      }

      <!-- Confirmation Modal: Claim Released Room (Phase 5) -->
      @if (pendingClaimModal(); as modal) {
        <div class="minimal-modal-backdrop" (click)="closeClaimModal()">
          <div class="minimal-modal-card" (click)="$event.stopPropagation()">
            <h2>Claim Room {{ modal.roomNumber }}?</h2>
            <p class="mid">
              Interval {{ modal.slotStart | date:'mediumDate' }} at {{ modal.slotStart | date:'HH:mm' }}. The first queued claimant to confirm claims the room.
            </p>
            <div class="dialog-actions">
              <button class="btn" (click)="closeClaimModal()" [disabled]="actionLoading()">Dismiss</button>
              <button class="btn solid" (click)="confirmClaim()" [disabled]="actionLoading()">
                {{ actionLoading() ? 'Claiming...' : 'Claim room' }}
              </button>
            </div>
          </div>
        </div>
      }
  `,
  styles: [],
})
export class DashboardComponent implements OnInit, OnDestroy {
  authService = inject(AuthService);
  private roomService = inject(RoomService);
  private router = inject(Router);

  // Tab State: 'next-interval' | 'timeline' | 'my-bookings' | 'inbox'
  activeTab = signal<'next-interval' | 'timeline' | 'my-bookings' | 'inbox'>('next-interval');
  accountMenuOpen = signal<boolean>(false);

  // Phase 6: Notification Inbox State
  inboxNotifications = signal<NotificationItem[]>([]);
  activeClaims = signal<NotificationItem[]>([]);
  unreadNotificationCount = signal<number>(0);
  unreadFailureCount = signal<number>(0);
  activeClaimCount = signal<number>(0);
  inboxLoading = signal<boolean>(false);
  historyNotifications = computed(() => this.inboxNotifications());

  // Next-Interval Grid State
  rooms = signal<RoomGridItem[]>([]);
  activeReservations = signal<ActiveReservation[]>([]);
  slotStart = signal<string>('');
  slotEnd = signal<string>('');
  serverTime = signal<string>('');
  secondsUntilFlip = signal<number>(0);
  maxRoomsPerRequest = signal<number>(5);

  // Multi-room batch selection state
  selectedRoomIds = signal<string[]>([]);
  isCapReached = computed(() => this.selectedRoomIds().length >= this.maxRoomsPerRequest());

  // Phase 4: Room 24h Timeline State
  selectedTimelineRoomId = signal<string | null>(null);
  timelineData = signal<SlotTimelineResponse | null>(null);
  timelineLoading = signal<boolean>(false);
  currentTimelineRoomNumber = computed(() => {
    const r = this.rooms().find((rm) => rm.roomId === this.selectedTimelineRoomId());
    return r ? r.roomNumber : '';
  });

  // Timeline Matrix State (Redesigned UI)
  timelineHourOffset = signal<number>(0);
  allRoomTimelines = signal<Map<string, SlotTimelineResponse>>(new Map());
  selectedTimelineCell = signal<TimelineCellInfo | null>(null);

  currentTimelineHourLabel = computed(() => {
    const offset = this.timelineHourOffset();
    const now = new Date();
    const start = new Date(now.getFullYear(), now.getMonth(), now.getDate(), now.getHours() + offset, 0, 0, 0);
    const endHour = (start.getHours() + 1) % 24;
    const isToday = start.getDate() === now.getDate() && start.getMonth() === now.getMonth();
    const dayPrefix = isToday ? 'Today' : 'Tomorrow';
    const hh = start.getHours().toString().padStart(2, '0');
    const nextHh = endHour.toString().padStart(2, '0');
    return `${dayPrefix} ${hh}:00–${nextHh}:00`;
  });

  currentTimelineHourHeaders = computed(() => {
    const offset = this.timelineHourOffset();
    const now = new Date();
    const start = new Date(now.getFullYear(), now.getMonth(), now.getDate(), now.getHours() + offset, 0, 0, 0);
    const hh = start.getHours().toString().padStart(2, '0');
    return Array.from({ length: 12 }, (_, i) => {
      return i % 3 === 0 ? `${hh}:${(i * 5).toString().padStart(2, '0')}` : '';
    });
  });

  timelineMatrixRows = computed<TimelineMatrixRow[]>(() => {
    const rms = this.rooms();
    const timelineMap = this.allRoomTimelines();
    const offset = this.timelineHourOffset();
    const now = new Date();
    const baseHour = new Date(now.getFullYear(), now.getMonth(), now.getDate(), now.getHours() + offset, 0, 0, 0);

    return rms.map((room) => {
      const timeline = timelineMap.get(room.roomId);
      const cells: TimelineCellInfo[] = [];

      for (let i = 0; i < 12; i++) {
        const slotStartTime = new Date(baseHour.getTime() + i * 5 * 60 * 1000);
        const slotEndTime = new Date(slotStartTime.getTime() + 5 * 60 * 1000);
        const startIso = slotStartTime.toISOString();
        const endIso = slotEndTime.toISOString();

        const rawSlot = timeline?.slots?.find((s) => {
          const sTime = new Date(s.slotStart).getTime();
          return Math.abs(sTime - slotStartTime.getTime()) < 30000;
        });

        const diffMs = slotStartTime.getTime() - now.getTime();
        const isPastOrClosed = diffMs <= 10 * 60 * 1000;

        let visualState: 'free' | 'booked' | 'waitlist' | 'yours' | 'closed' = 'free';
        let detailText = "You'll be booked.";
        let actionButtonText: string | null = 'Book';

        if (isPastOrClosed || (rawSlot && rawSlot.action === 'UNAVAILABLE')) {
          visualState = 'closed';
          detailText = 'Starts in under 10 minutes. Booking is closed.';
          actionButtonText = null;
        } else if (rawSlot) {
          switch (rawSlot.action) {
            case 'BOOK':
              visualState = 'free';
              detailText = "You'll be booked.";
              actionButtonText = 'Book';
              break;
            case 'JOIN_QUEUE':
              visualState = 'booked';
              detailText = `Taken (${rawSlot.waitingCount || 0} waiting). You'll join the waitlist.`;
              actionButtonText = 'Join waitlist';
              break;
            case 'CLAIM_OPEN':
              visualState = 'waitlist';
              detailText = 'Claim round open! Available to claim now.';
              actionButtonText = 'Claim';
              break;
            case 'YOURS_BOOKED':
              visualState = 'yours';
              detailText = rawSlot.cancellable ? 'Yours. Cancel until 10 minutes before.' : 'Yours. Cancel window closed.';
              actionButtonText = rawSlot.cancellable ? 'Cancel' : null;
              break;
            case 'YOURS_SCHEDULED':
              visualState = 'waitlist';
              detailText = rawSlot.cancellable ? "You're on the waitlist." : "You're on the waitlist. Cutoff reached.";
              actionButtonText = rawSlot.cancellable ? 'Leave waitlist' : null;
              break;
          }
        }

        cells.push({
          roomId: room.roomId,
          roomNumber: room.roomNumber,
          slotStart: startIso,
          slotEnd: endIso,
          visualState,
          detailText,
          actionButtonText,
          rawSlot,
        });
      }

      return {
        roomId: room.roomId,
        roomNumber: room.roomNumber,
        cells,
      };
    });
  });

  // Computed hourly grouping of 288 slots (12 slots per hour across 24 hours)
  hourlyGroups = computed<HourlySlotGroup[]>(() => {
    const data = this.timelineData();
    if (!data || !data.slots || data.slots.length === 0) return [];

    const map = new Map<string, SlotTimelineItem[]>();
    for (const slot of data.slots) {
      const d = new Date(slot.slotStart);
      const hourKey = d.toLocaleDateString([], { month: 'short', day: 'numeric' }) +
        ' — ' + d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', hour12: false });
      // Group by date + hour (e.g. "Nov 12, 14:00")
      const hourBlock = d.toLocaleDateString([], { month: 'short', day: 'numeric' }) + ' ' +
        d.getHours().toString().padStart(2, '0') + ':00 – ' +
        ((d.getHours() + 1) % 24).toString().padStart(2, '0') + ':00';

      if (!map.has(hourBlock)) {
        map.set(hourBlock, []);
      }
      map.get(hourBlock)!.push(slot);
    }

    return Array.from(map.entries()).map(([hourLabel, slots]) => ({
      hourLabel,
      slots,
    }));
  });

  // Phase 4: My Upcoming Reservations State
  myUpcomingReservations = signal<FutureReservationSummary[]>([]);
  bookedReservations = computed(() =>
    this.myUpcomingReservations().filter((r) => r.status === 'BOOKED')
  );
  waitlistedReservations = computed(() =>
    this.myUpcomingReservations().filter((r) => r.status === 'SCHEDULED')
  );

  // Modals & Pending Actions
  pendingBatchModal = signal<boolean>(false);
  pendingLeaveReservation = signal<ActiveReservation | null>(null);
  pendingFutureBookModal = signal<{ roomId: string; roomNumber: string; slot: SlotTimelineItem } | null>(null);
  pendingCancelReservation = signal<FutureReservationSummary | null>(null);
  pendingClaimModal = signal<{ roomId: string; roomNumber: string; slotStart: string; deadline?: string } | null>(null);
  currentServerTime = signal<number>(Date.now());
  actionLoading = signal<boolean>(false);

  // Notifications
  notificationMessage = signal<string | null>(null);
  notificationType = signal<'success' | 'error' | 'warning'>('success');
  unavailableRoomsList = signal<string[]>([]);

  private timerIntervalId: any = null;
  private pollIntervalId: any = null;
  private serverTimeOffsetMs = 0;

  ngOnInit(): void {
    this.refreshAll();

    // Visibility listener to pause background polling when tab is hidden
    if (typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', this.handleVisibilityChange);
    }

    // 1-second countdown ticker
    this.timerIntervalId = setInterval(() => {
      this.tick();
    }, 1000);

    // 8-second polling for grid updates, inbox, and claims
    this.pollIntervalId = setInterval(() => {
      this.pollBackgroundData();
    }, 8000);
  }

  ngOnDestroy(): void {
    if (this.timerIntervalId) clearInterval(this.timerIntervalId);
    if (this.pollIntervalId) clearInterval(this.pollIntervalId);
    if (typeof document !== 'undefined') {
      document.removeEventListener('visibilitychange', this.handleVisibilityChange);
    }
  }

  private handleVisibilityChange = () => {
    if (typeof document !== 'undefined' && !document.hidden) {
      this.pollBackgroundData();
    }
  };

  switchTab(tab: 'next-interval' | 'timeline' | 'my-bookings' | 'inbox'): void {
    this.activeTab.set(tab);
    if (tab === 'timeline') {
      this.loadAllTimelines();
    } else if (tab === 'my-bookings') {
      this.loadMyBookings();
    } else if (tab === 'inbox') {
      this.loadNotifications(true);
    }
  }

  refreshAll(): void {
    this.loadGrid();
    this.loadActiveRooms();
    this.loadMyBookings();
    this.loadNotifications();
    if (this.activeTab() === 'timeline') {
      this.loadAllTimelines();
    }
  }

  private pollBackgroundData(): void {
    if (typeof document !== 'undefined' && document.hidden) {
      return; // Tab hidden - pause background polling
    }
    this.loadGrid();
    this.loadActiveRooms();
    this.loadNotifications();
    if (this.activeTab() === 'my-bookings') {
      this.loadMyBookings();
    } else if (this.activeTab() === 'timeline') {
      this.loadAllTimelines();
    } else if (this.activeTab() === 'inbox') {
      this.loadNotifications();
    }
  }

  loadGrid(): void {
    this.roomService.getGrid().subscribe({
      next: (res) => {
        this.rooms.set(res.rooms);
        this.slotStart.set(res.slotStart);
        this.slotEnd.set(res.slotEnd);
        this.serverTime.set(res.serverTime);
        this.maxRoomsPerRequest.set(res.maxRoomsPerRequest || 5);

        // Drop any selected rooms that became occupied by others
        this.selectedRoomIds.update((ids) =>
          ids.filter((id) => {
            const rm = res.rooms.find((r) => r.roomId === id);
            return rm && !rm.occupied;
          })
        );

        const serverNowMs = new Date(res.serverTime).getTime();
        this.serverTimeOffsetMs = serverNowMs - Date.now();

        this.updateFlipCountdown();

        // Default timeline room if not yet chosen
        if (!this.selectedTimelineRoomId() && res.rooms.length > 0) {
          this.selectedTimelineRoomId.set(res.rooms[0].roomId);
        }
      },
      error: (err) => {
        if (err.status === 401) {
          this.router.navigate(['/login']);
        }
      },
    });
  }

  loadActiveRooms(): void {
    this.roomService.getActiveRooms().subscribe({
      next: (res) => {
        this.activeReservations.set(res.activeReservations);
      },
      error: (err) => {
        if (err.status === 401) {
          this.router.navigate(['/login']);
        }
      },
    });
  }

  // --- Phase 4: Timeline Methods ---

  selectTimelineRoom(roomId: string): void {
    this.selectedTimelineRoomId.set(roomId);
    this.loadTimeline(roomId);
  }

  loadTimeline(roomId: string): void {
    this.timelineLoading.set(true);
    this.roomService.getRoomTimeline(roomId).subscribe({
      next: (res) => {
        this.timelineLoading.set(false);
        this.timelineData.set(res);
        this.allRoomTimelines.update((map) => {
          const next = new Map(map);
          next.set(roomId, res);
          return next;
        });
      },
      error: (err) => {
        this.timelineLoading.set(false);
        const msg = err?.error?.message || 'Failed to load room timeline';
        this.showNotification(msg, 'error');
      },
    });
  }

  loadAllTimelines(): void {
    const rms = this.rooms();
    if (!rms || rms.length === 0) return;
    this.timelineLoading.set(true);

    const reqs = rms.map((r) => this.roomService.getRoomTimeline(r.roomId));
    forkJoin(reqs).subscribe({
      next: (responses) => {
        const map = new Map<string, SlotTimelineResponse>();
        responses.forEach((res) => map.set(res.roomId, res));
        this.allRoomTimelines.set(map);
        this.timelineLoading.set(false);
      },
      error: (err) => {
        this.timelineLoading.set(false);
        console.error('Failed to load room timelines', err);
      },
    });
  }

  prevTimelineHour(): void {
    this.timelineHourOffset.update((h) => Math.max(0, h - 1));
    this.selectedTimelineCell.set(null);
  }

  nextTimelineHour(): void {
    this.timelineHourOffset.update((h) => Math.min(23, h + 1));
    this.selectedTimelineCell.set(null);
  }

  selectTimelineCell(row: TimelineMatrixRow, cell: TimelineCellInfo): void {
    if (cell.visualState === 'closed') return;
    const current = this.selectedTimelineCell();
    if (current && current.roomId === row.roomId && current.slotStart === cell.slotStart) {
      this.selectedTimelineCell.set(null);
    } else {
      this.selectedTimelineCell.set(cell);
    }
  }

  executeTimelineCellAction(cell: TimelineCellInfo): void {
    if (cell.visualState === 'closed' || !cell.actionButtonText) return;

    if (cell.actionButtonText === 'Book' || cell.actionButtonText === 'Join waitlist') {
      const slotItem: SlotTimelineItem = cell.rawSlot ?? {
        slotStart: cell.slotStart,
        slotEnd: cell.slotEnd,
        action: (cell.actionButtonText === 'Book' ? 'BOOK' : 'JOIN_QUEUE') as SlotAction,
        waitingCount: 0,
        cancellable: false,
        claimable: false,
      };
      this.openFutureBookModal(cell.roomId, cell.roomNumber, slotItem);
    } else if (cell.actionButtonText === 'Claim') {
      this.openClaimModal(cell.roomId, cell.roomNumber, cell.slotStart, cell.rawSlot?.claimDeadline);
    } else if (cell.actionButtonText === 'Cancel' || cell.actionButtonText === 'Leave waitlist') {
      const matching = this.myUpcomingReservations().find(
        (r) => r.roomId === cell.roomId && new Date(r.slotStart).getTime() === new Date(cell.slotStart).getTime()
      );
      if (matching) {
        this.openCancelModal(matching);
      } else {
        const summary: FutureReservationSummary = {
          reservationId: cell.rawSlot ? (cell.rawSlot as any).reservationId || '' : '',
          roomId: cell.roomId,
          roomNumber: cell.roomNumber,
          slotStart: cell.slotStart,
          slotEnd: cell.slotEnd,
          status: cell.visualState === 'yours' ? 'BOOKED' : 'SCHEDULED',
          createdAt: new Date().toISOString(),
          cancellationDeadline: new Date(new Date(cell.slotStart).getTime() - 10 * 60 * 1000).toISOString(),
          cancellable: true,
        };
        this.openCancelModal(summary);
      }
    }
  }

  openFutureBookModal(roomId: string, roomNumber: string, slot: SlotTimelineItem): void {
    this.pendingFutureBookModal.set({ roomId, roomNumber, slot });
  }

  closeFutureBookModal(): void {
    this.pendingFutureBookModal.set(null);
  }

  confirmFutureBook(): void {
    const modal = this.pendingFutureBookModal();
    if (!modal) return;

    this.actionLoading.set(true);
    this.roomService.futureBook({ roomId: modal.roomId, slotStart: modal.slot.slotStart }).subscribe({
      next: (res) => {
        this.actionLoading.set(false);
        this.closeFutureBookModal();
        const outcomeMsg = res.status === 'BOOKED'
          ? `✓ Confirmed booking for Room ${res.roomNumber} (${this.formatTimeSlot(res.slotStart, res.slotEnd)})`
          : `⏳ Joined waiting list queue for Room ${res.roomNumber} (${this.formatTimeSlot(res.slotStart, res.slotEnd)})`;
        this.showNotification(outcomeMsg, 'success');
        this.loadTimeline(modal.roomId);
        this.loadAllTimelines();
        this.loadMyBookings();
      },
      error: (err) => {
        this.actionLoading.set(false);
        this.closeFutureBookModal();
        const msg = err?.error?.message || 'Failed to book future slot';
        this.showNotification(msg, 'error');
        this.loadTimeline(modal.roomId);
      },
    });
  }

  // --- Phase 4: My Upcoming Bookings Methods ---

  loadMyBookings(): void {
    this.roomService.getMyFutureReservations().subscribe({
      next: (res) => {
        this.myUpcomingReservations.set(res.reservations);
      },
      error: (err) => {
        if (err.status === 401) {
          this.router.navigate(['/login']);
        }
      },
    });
  }

  openCancelModal(res: FutureReservationSummary): void {
    this.pendingCancelReservation.set(res);
  }

  closeCancelModal(): void {
    this.pendingCancelReservation.set(null);
  }

  confirmCancel(): void {
    const res = this.pendingCancelReservation();
    if (!res) return;

    this.actionLoading.set(true);
    this.roomService.cancelReservation(res.reservationId).subscribe({
      next: () => {
        this.actionLoading.set(false);
        this.closeCancelModal();
        this.showNotification(`Cancelled reservation for Room ${res.roomNumber} successfully.`, 'success');
        this.loadMyBookings();
        this.loadAllTimelines();
        if (this.selectedTimelineRoomId()) {
          this.loadTimeline(this.selectedTimelineRoomId()!);
        }
      },
      error: (err) => {
        this.actionLoading.set(false);
        this.closeCancelModal();
        const msg = err?.error?.message || 'Failed to cancel reservation';
        this.showNotification(msg, 'error');
        this.loadMyBookings();
      },
    });
  }

  // --- Phase 5: Claim Methods ---

  openClaimModal(roomId: string, roomNumber: string, slotStart: string, deadline?: string): void {
    this.pendingClaimModal.set({ roomId, roomNumber, slotStart, deadline });
  }

  closeClaimModal(): void {
    this.pendingClaimModal.set(null);
  }

  confirmClaim(): void {
    const modal = this.pendingClaimModal();
    if (!modal) return;

    this.actionLoading.set(true);
    this.roomService.claimSlot({ roomId: modal.roomId, slotStart: modal.slotStart }).subscribe({
      next: (res) => {
        this.actionLoading.set(false);
        this.closeClaimModal();
        this.showNotification(`⚡ ${res.message || 'Slot successfully claimed! Your reservation is confirmed.'}`, 'success');
        this.loadMyBookings();
        this.loadNotifications();
        this.loadAllTimelines();
        if (this.selectedTimelineRoomId()) {
          this.loadTimeline(this.selectedTimelineRoomId()!);
        }
      },
      error: (err) => {
        this.actionLoading.set(false);
        this.closeClaimModal();
        const msg = err?.error?.message || 'Failed to claim slot';
        if (err.status === 409) {
          this.showNotification(`⚠️ ${msg}`, 'warning');
        } else {
          this.showNotification(msg, 'error');
        }
        this.loadMyBookings();
        this.loadNotifications();
        if (this.selectedTimelineRoomId()) {
          this.loadTimeline(this.selectedTimelineRoomId()!);
        }
      },
    });
  }

  // --- Phase 6: Notification & Inbox Methods ---

  loadNotifications(showSpinner = false): void {
    if (showSpinner) this.inboxLoading.set(true);
    this.roomService.getNotificationInbox().subscribe({
      next: (resp) => {
        this.inboxNotifications.set(resp.notifications || []);
        this.unreadNotificationCount.set(resp.unreadCount || 0);
        this.unreadFailureCount.set(resp.unreadFailureCount || 0);
        this.activeClaimCount.set(resp.activeClaimCount || 0);
        if (showSpinner) this.inboxLoading.set(false);
      },
      error: () => {
        if (showSpinner) this.inboxLoading.set(false);
      },
    });

    this.roomService.getActiveClaims().subscribe({
      next: (resp) => {
        this.activeClaims.set(resp.claims || []);
      },
      error: () => {},
    });
  }

  refreshNotifications(): void {
    this.loadNotifications(true);
  }

  markAsRead(id: string): void {
    this.actionLoading.set(true);
    this.roomService.markNotificationAsRead(id).subscribe({
      next: () => {
        this.actionLoading.set(false);
        this.inboxNotifications.update((list) =>
          list.map((item) => (item.id === id ? { ...item, status: 'READ', isRead: true } : item))
        );
        this.unreadFailureCount.update((c) => Math.max(0, c - 1));
        this.unreadNotificationCount.update((c) => Math.max(0, c - 1));
      },
      error: () => {
        this.actionLoading.set(false);
        this.showNotification('Could not mark notification as read', 'error');
      },
    });
  }

  markAllRead(): void {
    this.actionLoading.set(true);
    this.roomService.markAllNotificationsAsRead().subscribe({
      next: () => {
        this.actionLoading.set(false);
        this.inboxNotifications.update((list) =>
          list.map((item) => (item.type === 'SCHEDULE_FAILURE' ? { ...item, status: 'READ', isRead: true } : item))
        );
        this.unreadNotificationCount.update((c) => Math.max(0, c - this.unreadFailureCount()));
        this.unreadFailureCount.set(0);
        this.showNotification('✓ All failure notifications marked as read', 'success');
      },
      error: () => {
        this.actionLoading.set(false);
        this.showNotification('Could not mark all notifications as read', 'error');
      },
    });
  }

  isClaimExpired(deadlineStr?: string): boolean {
    if (!deadlineStr) return true;
    return new Date(deadlineStr).getTime() <= this.currentServerTime();
  }

  getClaimCountdown(deadlineStr?: string): string {
    if (!deadlineStr) return '';
    const nowMs = this.currentServerTime();
    const diffMs = new Date(deadlineStr).getTime() - nowMs;
    if (diffMs <= 0) return 'Expired';
    const totalSec = Math.floor(diffMs / 1000);
    const m = Math.floor(totalSec / 60);
    const s = totalSec % 60;
    return `${m}m ${s < 10 ? '0' : ''}${s}s`;
  }

  // --- Flip and Timer Countdown Helpers ---

  private tick(): void {
    const currentServerTimeMs = Date.now() + this.serverTimeOffsetMs;
    this.currentServerTime.set(currentServerTimeMs);

    // Tick down active reservations
    this.activeReservations.update((reservations) =>
      reservations.map((res) => {
        const endMs = new Date(res.slotEnd).getTime();
        const rem = Math.max(0, Math.floor((endMs - currentServerTimeMs) / 1000));
        return { ...res, remainingSeconds: rem };
      }).filter((res) => res.remainingSeconds > 0)
    );

    // Tick down flip timer
    this.updateFlipCountdown();
  }

  private updateFlipCountdown(): void {
    if (!this.slotStart()) return;
    const currentServerTimeMs = Date.now() + this.serverTimeOffsetMs;
    const targetSlotStartMs = new Date(this.slotStart()).getTime();
    const remaining = Math.max(0, Math.floor((targetSlotStartMs - currentServerTimeMs) / 1000));
    this.secondsUntilFlip.set(remaining);

    // If flip timer reaches zero, refresh everything
    if (remaining === 0) {
      this.clearSelection();
      setTimeout(() => {
        this.refreshAll();
        if (this.selectedTimelineRoomId()) {
          this.loadTimeline(this.selectedTimelineRoomId()!);
        }
      }, 1000);
    }
  }

  // --- Multi-Room Selection Methods (Phase 3) ---

  isSelected(roomId: string): boolean {
    return this.selectedRoomIds().includes(roomId);
  }

  onCardClick(room: RoomGridItem): void {
    if (room.occupied || room.yours) return;
    this.toggleRoomSelection(room);
  }

  toggleRoomSelection(room: RoomGridItem): void {
    if (room.occupied || room.yours) return;

    if (this.isSelected(room.roomId)) {
      this.selectedRoomIds.update((ids) => ids.filter((id) => id !== room.roomId));
    } else {
      if (this.isCapReached()) {
        this.showNotification(`You can select up to ${this.maxRoomsPerRequest()} rooms per request.`, 'error');
        return;
      }
      this.selectedRoomIds.update((ids) => [...ids, room.roomId]);
    }
  }

  clearSelection(): void {
    this.selectedRoomIds.set([]);
  }

  getSelectedRoomObjects(): RoomGridItem[] {
    const ids = this.selectedRoomIds();
    return this.rooms().filter((r) => ids.includes(r.roomId));
  }

  openBatchModal(): void {
    if (this.selectedRoomIds().length === 0) return;
    this.pendingBatchModal.set(true);
  }

  closeBatchModal(): void {
    this.pendingBatchModal.set(false);
  }

  confirmBatchBooking(): void {
    const ids = this.selectedRoomIds();
    if (ids.length === 0) return;

    this.actionLoading.set(true);
    this.roomService.bookBatch({ roomIds: ids, slotStart: this.slotStart() }).subscribe({
      next: (res) => {
        this.actionLoading.set(false);
        this.closeBatchModal();
        this.clearSelection();
        this.showNotification(
          `Successfully reserved ${res.reservations.length} room(s) for interval ${this.formatTimeSlot(res.slotStart, res.slotEnd)}!`,
          'success'
        );
        this.refreshAll();
      },
      error: (err) => {
        this.actionLoading.set(false);
        this.closeBatchModal();

        const unavailable: string[] = err?.error?.unavailableRooms || [];
        this.unavailableRoomsList.set(unavailable);

        if (unavailable.length > 0) {
          this.selectedRoomIds.update((currentIds) =>
            currentIds.filter((id) => {
              const rm = this.rooms().find((r) => r.roomId === id);
              return rm && !unavailable.includes(rm.roomNumber);
            })
          );
          this.showNotification(
            `Batch booking failed: Room(s) ${unavailable.join(', ')} were just reserved by another user. All-or-nothing rollback applied.`,
            'error'
          );
        } else {
          const message = err?.error?.message || 'Failed to book rooms';
          this.showNotification(message, 'error');
        }

        this.refreshAll();
      },
    });
  }

  // --- Leave Room Methods (Phase 2) ---

  openLeaveModal(res: ActiveReservation): void {
    this.pendingLeaveReservation.set(res);
  }

  closeLeaveModal(): void {
    this.pendingLeaveReservation.set(null);
  }

  confirmLeave(): void {
    const res = this.pendingLeaveReservation();
    if (!res) return;

    this.actionLoading.set(true);
    this.roomService.leaveRoom(res.reservationId).subscribe({
      next: () => {
        this.actionLoading.set(false);
        this.closeLeaveModal();
        this.showNotification(`Vacated Room ${res.roomNumber} successfully.`, 'success');
        this.refreshAll();
      },
      error: (err) => {
        this.actionLoading.set(false);
        this.closeLeaveModal();
        const message = err?.error?.message || 'Failed to vacate room';
        this.showNotification(message, 'error');
        this.refreshAll();
      },
    });
  }

  // --- Notifications & Helpers ---

  showNotification(msg: string, type: 'success' | 'error' | 'warning'): void {
    this.notificationMessage.set(msg);
    this.notificationType.set(type);
    if (type !== 'error') {
      this.unavailableRoomsList.set([]);
    }
    setTimeout(() => {
      if (this.notificationMessage() === msg) {
        this.clearNotification();
      }
    }, 7000);
  }

  clearNotification(): void {
    this.notificationMessage.set(null);
    this.unavailableRoomsList.set([]);
  }

  formatRemaining(totalSeconds: number): string {
    const mins = Math.floor(totalSeconds / 60);
    const secs = totalSeconds % 60;
    return `${mins.toString().padStart(2, '0')}:${secs.toString().padStart(2, '0')}`;
  }

  formatTimeSlot(startIso: string, endIso: string): string {
    if (!startIso || !endIso) return '';
    const start = new Date(startIso).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', hour12: false });
    const end = new Date(endIso).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', hour12: false });
    return `${start} – ${end}`;
  }

  formatReservationTime(res: FutureReservationSummary): string {
    if (!res.slotStart || !res.slotEnd) return '';
    const start = new Date(res.slotStart);
    const end = new Date(res.slotEnd);
    const now = new Date();

    const isToday =
      start.getDate() === now.getDate() &&
      start.getMonth() === now.getMonth() &&
      start.getFullYear() === now.getFullYear();

    const tomorrow = new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1);
    const isTomorrow =
      start.getDate() === tomorrow.getDate() &&
      start.getMonth() === tomorrow.getMonth() &&
      start.getFullYear() === tomorrow.getFullYear();

    const dayLabel = isToday ? 'Today' : isTomorrow ? 'Tomorrow' : start.toLocaleDateString([], { month: 'short', day: 'numeric' });
    const startTime = start.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', hour12: false });
    const endTime = end.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', hour12: false });

    return `${dayLabel} ${startTime}–${endTime}`;
  }

  formatNotifTime(slotStartIso?: string): string {
    if (!slotStartIso) return '';
    const d = new Date(slotStartIso);
    const now = new Date();
    const isToday =
      d.getDate() === now.getDate() &&
      d.getMonth() === now.getMonth() &&
      d.getFullYear() === now.getFullYear();

    const yesterday = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 1);
    const isYesterday =
      d.getDate() === yesterday.getDate() &&
      d.getMonth() === yesterday.getMonth() &&
      d.getFullYear() === yesterday.getFullYear();

    const day = isToday ? 'today' : isYesterday ? 'yesterday' : d.toLocaleDateString([], { month: 'short', day: 'numeric' });
    const time = d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', hour12: false });
    return `${day} ${time}`;
  }

  formatNotifRelative(createdIso?: string): string {
    if (!createdIso) return '';
    const diffSec = Math.floor((Date.now() - new Date(createdIso).getTime()) / 1000);
    if (diffSec < 60) return 'Just now';
    if (diffSec < 3600) return `${Math.floor(diffSec / 60)} min ago`;
    if (diffSec < 86400) return `${Math.floor(diffSec / 3600)}h ago`;
    const d = new Date(createdIso);
    const now = new Date();
    const yesterday = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 1);
    if (d.getDate() === yesterday.getDate() && d.getMonth() === yesterday.getMonth() && d.getFullYear() === yesterday.getFullYear()) {
      return 'Yesterday';
    }
    return d.toLocaleDateString([], { month: 'short', day: 'numeric' });
  }

  onLogout(): void {
    this.authService.logout().subscribe({
      next: () => this.router.navigate(['/login']),
      error: () => this.router.navigate(['/login']),
    });
  }

  toggleAccountMenu(): void {
    this.accountMenuOpen.update((v) => !v);
  }

  @HostListener('document:click', ['$event'])
  onDocumentClick(event: MouseEvent): void {
    const target = event.target as HTMLElement;
    if (!target.closest('.me')) {
      this.accountMenuOpen.set(false);
    }
  }
}
