package org.linkwave.chatservice.roombooking;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.mail.MailException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class RoomBookingService {

    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final RoomBookingCommandParser commandParser;
    private final RoomBookingRepository repository;
    private final RoomBookingEmailService emailService;
    private final BotNotificationService botNotificationService;
    private final MongoTemplate mongoTemplate;

    @Value("${room-booking.default-duration-minutes:120}")
    private int defaultDurationMinutes;

    @Value("${room-booking.max-attendees:2000}")
    private int maxAttendees;

    @Value("${room-booking.response-token-ttl-hours:72}")
    private long responseTokenTtlHours;

    /** Validates, persists and emails a request. An unsuccessful mail attempt is retained as EMAIL_FAILED for audit. */
    public String requestBooking(Long requesterId, String requesterUsername, String requesterName,
                                 String requesterPhone, String command) {
        final LocalDate today = LocalDate.now(ZONE);
        final RoomBookingCommandParser.BookingRequest request;
        try {
            request = commandParser.parse(command, today);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }

        if (request.date().isBefore(today)) {
            return "Ngày đặt phòng đã qua. Hãy nhập ngày hôm nay hoặc một ngày trong tương lai.";
        }
        if (request.date().equals(today)
                && !request.startTime().isAfter(LocalTime.now(ZONE))) {
            return "Giờ bắt đầu phải ở tương lai. Vui lòng kiểm tra lại -gio.";
        }
        if (maxAttendees <= 0 || responseTokenTtlHours <= 0
                || (request.durationMinutes() == null
                && (defaultDurationMinutes < 15 || defaultDurationMinutes > 480))) {
            log.error("Cấu hình room-booking không hợp lệ: maxAttendees={}, defaultDuration={}, tokenTtlHours={}",
                    maxAttendees, defaultDurationMinutes, responseTokenTtlHours);
            return "Tính năng đặt phòng hiện chưa được cấu hình đúng. Vui lòng liên hệ quản trị viên.";
        }
        if (request.attendeeCount() > maxAttendees) {
            return "Số lượng sinh viên tối đa được phép yêu cầu là " + maxAttendees + ".";
        }
        final int durationMinutes = request.durationMinutes() == null
                ? defaultDurationMinutes : request.durationMinutes();

        if (durationMinutes < 15 || durationMinutes > 480
                || !request.startTime().plusMinutes(durationMinutes).isAfter(request.startTime())) {
            return "Thời lượng cuộc họp không hợp lệ hoặc kết thúc sau nửa đêm. Hãy chọn từ 15 đến 480 phút và giờ kết thúc trong cùng ngày.";
        }

        final Instant now = Instant.now();
        final LocalTime requestedEnd = request.startTime().plusMinutes(durationMinutes);
        final Optional<RoomBooking> conflict = findOwnConflict(
                requesterId, request.date(), request.startTime(), requestedEnd, now);
        if (conflict.isPresent()) {
            return describeConflict(conflict.get());
        }

        final String rawToken = createToken();
        final RoomBooking booking = repository.save(RoomBooking.builder()
                .requesterId(requesterId)
                .requesterUsername(requesterUsername)
                .date(request.date())
                .startTime(request.startTime())
                .durationMinutes(durationMinutes)
                .attendeeCount(request.attendeeCount())
                .status(RoomBookingStatus.PENDING)
                .responseTokenHash(sha256(rawToken))
                .responseTokenExpiresAt(now.plusSeconds(responseTokenTtlHours * 3600))
                .createdAt(now)
                .build());

        try {
            emailService.sendRequest(booking, requesterName, requesterPhone, rawToken, responseTokenTtlHours);
        } catch (MailException | IllegalStateException e) {
            log.error("Không gửi được email cho yêu cầu đặt phòng {}: {}", booking.getId(), e.getMessage());
            booking.setStatus(RoomBookingStatus.EMAIL_FAILED);
            booking.setResponseTokenHash(null);
            booking.setResponseTokenExpiresAt(null);
            repository.save(booking);
            return "Không thể gửi email đến bộ phận sắp xếp phòng họp. Yêu cầu chưa được chuyển đi; "
                    + "vui lòng thử lại sau hoặc liên hệ quản trị viên.";
        }

        final LocalTime endTime = request.startTime().plusMinutes(durationMinutes);
        return "Đã gửi yêu cầu đặt phòng họp đến bộ phận sắp xếp.\n"
                + "Mã yêu cầu: " + booking.getId() + "\n"
                + "Ngày: " + request.date().format(DATE) + "\n"
                + "Thời gian: " + request.startTime().format(TIME) + " – " + endTime.format(TIME)
                + " (" + durationMinutes + " phút)\n"
                + "Số lượng sinh viên: " + request.attendeeCount() + "\n"
                + "Trạng thái: Đang chờ bộ phận sắp xếp xác nhận. SGU Bot sẽ thông báo khi có kết quả.";
    }

    /**
     * Cancels one of the caller's own bookings. Only PENDING or APPROVED bookings that have not started yet can be
     * cancelled. The status change is atomic, and the one-time response token is cleared so the email link stops working.
     */
    public String cancelBooking(Long requesterId, String command) {
        final String[] parts = command == null ? new String[0] : command.trim().split("\\s+");
        if (parts.length != 2 || parts[1].isBlank()) {
            return "Sai cú pháp. Dùng: /huyphong <mã yêu cầu>. Xem mã bằng lệnh /lichhop.";
        }
        final String bookingId = parts[1];

        final RoomBooking booking = repository.findById(bookingId)
                .filter(found -> requesterId.equals(found.getRequesterId()))
                .orElse(null);
        if (booking == null) {
            return "Không tìm thấy lịch đặt phòng với mã này trong tài khoản của bạn.";
        }
        if (booking.getStatus() != RoomBookingStatus.PENDING && booking.getStatus() != RoomBookingStatus.APPROVED) {
            return "Lịch này đang ở trạng thái " + statusLabel(booking.getStatus()) + " nên không thể hủy.";
        }

        final Instant now = Instant.now();
        final LocalDate today = LocalDate.now(ZONE);
        final LocalTime currentTime = LocalTime.now(ZONE);
        if (booking.getDate().isBefore(today)
                || (booking.getDate().equals(today) && !booking.getStartTime().isAfter(currentTime))) {
            return "Lịch này đã bắt đầu hoặc đã qua nên không thể hủy.";
        }

        final Criteria criteria = new Criteria().andOperator(
                Criteria.where("id").is(bookingId),
                Criteria.where("requesterId").is(requesterId),
                Criteria.where("status").in(RoomBookingStatus.PENDING, RoomBookingStatus.APPROVED));
        final Update update = new Update()
                .set("status", RoomBookingStatus.CANCELLED)
                .set("cancelledAt", now)
                .set("responseTokenHash", null)
                .set("responseTokenExpiresAt", null);
        final RoomBooking cancelled = mongoTemplate.findAndModify(
                Query.query(criteria), update, FindAndModifyOptions.options().returnNew(true), RoomBooking.class);
        if (cancelled == null) {
            return "Lịch này vừa được cập nhật bởi hệ thống, vui lòng kiểm tra lại bằng /lichhop.";
        }

        final boolean wasApproved = booking.getStatus() == RoomBookingStatus.APPROVED;
        final String base = "Đã hủy lịch đặt phòng ngày " + cancelled.getDate().format(DATE)
                + " lúc " + cancelled.getStartTime().format(TIME)
                + " – " + cancelled.getStartTime().plusMinutes(cancelled.getDurationMinutes()).format(TIME)
                + ". Mã: " + cancelled.getId() + ".";
        try {
            emailService.sendCancellation(cancelled, wasApproved);
        } catch (MailException | IllegalStateException e) {
            log.error("Không gửi được email hủy yêu cầu đặt phòng {}: {}", cancelled.getId(), e.getMessage());
            return base + "\nLưu ý: lịch đã hủy trong hệ thống nhưng chưa gửi được thông báo cho bộ phận sắp xếp. "
                    + "Vui lòng liên hệ bộ phận trực tiếp.";
        }
        return base + "\nĐã thông báo cho bộ phận sắp xếp phòng họp.";
    }

    /** Upcoming approved room bookings belonging to the calling user only. */
    public String upcomingBookings(Long requesterId) {
        final LocalDate today = LocalDate.now(ZONE);
        final LocalTime now = LocalTime.now(ZONE);
        final List<RoomBooking> bookings = repository
                .findTop100ByRequesterIdAndStatusAndDateGreaterThanEqualOrderByDateAscStartTimeAsc(
                        requesterId, RoomBookingStatus.APPROVED, today)
                .stream()
                .filter(booking -> !booking.getDate().equals(today) || booking.getStartTime().isAfter(now))
                .limit(20)
                .toList();

        if (bookings.isEmpty()) {
            return "Bạn chưa có lịch phòng họp nào đã được xác nhận trong hôm nay hoặc thời gian tới.";
        }

        final StringBuilder result = new StringBuilder("Lịch phòng họp sắp tới của bạn:");
        for (RoomBooking booking : bookings) {
            final LocalTime end = booking.getStartTime().plusMinutes(booking.getDurationMinutes());
            result.append("\n- ").append(booking.getDate().format(DATE))
                    .append(" · ").append(booking.getStartTime().format(TIME))
                    .append(" – ").append(end.format(TIME))
                    .append(" · Phòng ").append(booking.getRoom())
                    .append(" · ").append(booking.getAttendeeCount()).append(" sinh viên")
                    .append(" · Mã ").append(booking.getId());
        }
        return result.toString();
    }

    /** Read-only preview used by the email link. GET never consumes the token or changes booking state. */
    public RoomBooking preview(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new IllegalArgumentException("Liên kết phản hồi không hợp lệ.");
        }
        final RoomBooking booking = repository.findByResponseTokenHashAndStatus(
                        sha256(rawToken), RoomBookingStatus.PENDING)
                .orElseThrow(() -> new IllegalStateException("Yêu cầu không tồn tại, đã xử lý hoặc liên kết không còn hiệu lực."));
        if (booking.getResponseTokenExpiresAt() == null || !booking.getResponseTokenExpiresAt().isAfter(Instant.now())) {
            throw new IllegalStateException("Liên kết phản hồi đã hết hạn. Vui lòng liên hệ người gửi yêu cầu.");
        }
        return booking;
    }

    /** Atomically consumes the one-time token so two people cannot make conflicting decisions. */
    public RoomBooking respond(String rawToken, RoomBookingDecision decision, String room) {
        if (rawToken == null || rawToken.isBlank() || decision == null) {
            throw new IllegalArgumentException("Thông tin phản hồi không hợp lệ.");
        }
        if (decision == RoomBookingDecision.APPROVE) {
            if (room == null || room.isBlank()) {
                throw new IllegalArgumentException("Vui lòng nhập số phòng trước khi xác nhận đồng ý.");
            }
            if (room.trim().length() > 32) {
                throw new IllegalArgumentException("Số phòng không được quá 32 ký tự.");
            }
        }

        final Instant now = Instant.now();
        final Criteria criteria = new Criteria().andOperator(
                Criteria.where("responseTokenHash").is(sha256(rawToken)),
                Criteria.where("status").is(RoomBookingStatus.PENDING),
                Criteria.where("responseTokenExpiresAt").gt(now));
        final Update update = new Update()
                .set("status", decision == RoomBookingDecision.APPROVE
                        ? RoomBookingStatus.APPROVED : RoomBookingStatus.REJECTED)
                .set("room", decision == RoomBookingDecision.APPROVE ? room.trim() : null)
                .set("respondedAt", now)
                .set("responseTokenHash", null)
                .set("responseTokenExpiresAt", null);

        final RoomBooking updated = mongoTemplate.findAndModify(
                Query.query(criteria), update, FindAndModifyOptions.options().returnNew(true), RoomBooking.class);
        if (updated == null) {
            throw new IllegalStateException("Yêu cầu đã được xử lý, liên kết không hợp lệ hoặc đã hết hạn.");
        }

        final String message = decision == RoomBookingDecision.APPROVE
                ? "Yêu cầu đặt phòng họp của bạn đã được chấp thuận.\n"
                + "Ngày: " + updated.getDate().format(DATE) + "\n"
                + "Thời gian: " + updated.getStartTime().format(TIME) + " – "
                + updated.getStartTime().plusMinutes(updated.getDurationMinutes()).format(TIME) + "\n"
                + "Phòng: " + updated.getRoom() + "\n"
                + "Số lượng sinh viên: " + updated.getAttendeeCount() + "\n"
                + "Mã yêu cầu: " + updated.getId()
                : "Yêu cầu đặt phòng họp ngày " + updated.getDate().format(DATE)
                + " lúc " + updated.getStartTime().format(TIME)
                + " đã bị bộ phận sắp xếp từ chối. Mã yêu cầu: " + updated.getId();
        botNotificationService.notifyUser(updated.getRequesterId(), message);
        return updated;
    }

    /** Pending requests whose link has expired can never be decided, so they must not block new bookings. */
    private static final List<RoomBookingStatus> BLOCKING_STATUSES =
            List.of(RoomBookingStatus.PENDING, RoomBookingStatus.APPROVED);

    private Optional<RoomBooking> findOwnConflict(Long requesterId, LocalDate date,
                                                  LocalTime start, LocalTime end, Instant now) {
        return repository.findByRequesterIdAndDateAndStatusIn(requesterId, date, BLOCKING_STATUSES).stream()
                .filter(existing -> isStillBlocking(existing, now))
                .filter(existing -> overlaps(start, end,
                        existing.getStartTime(), existing.getStartTime().plusMinutes(existing.getDurationMinutes())))
                .findFirst();
    }

    /** Package-private for unit tests. */
    static boolean isStillBlocking(RoomBooking booking, Instant now) {
        if (booking.getStatus() == RoomBookingStatus.APPROVED) {
            return true;
        }
        return booking.getStatus() == RoomBookingStatus.PENDING
                && booking.getResponseTokenExpiresAt() != null
                && booking.getResponseTokenExpiresAt().isAfter(now);
    }

    /** Half-open intervals: 15:00–16:00 and 16:00–17:00 do not overlap. Package-private for unit tests. */
    static boolean overlaps(LocalTime aStart, LocalTime aEnd, LocalTime bStart, LocalTime bEnd) {
        return aStart.isBefore(bEnd) && bStart.isBefore(aEnd);
    }

    private String describeConflict(RoomBooking existing) {
        final LocalTime existingEnd = existing.getStartTime().plusMinutes(existing.getDurationMinutes());
        return "Bạn đã có lịch họp trùng thời gian: ngày " + existing.getDate().format(DATE)
                + ", " + existing.getStartTime().format(TIME) + " – " + existingEnd.format(TIME)
                + " (mã " + existing.getId() + ", " + statusLabel(existing.getStatus()) + ")."
                + " Vui lòng chọn thời gian khác, "
                + "hoặc hủy lịch cũ bằng /huyphong <mã>.";
    }

    private static String statusLabel(RoomBookingStatus status) {
        return switch (status) {
            case PENDING -> "đang chờ duyệt";
            case APPROVED -> "đã duyệt";
            case REJECTED -> "bị từ chối";
            case EMAIL_FAILED -> "gửi email thất bại";
            case CANCELLED -> "đã hủy";
        };
    }

    private static String createToken() {
        final byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 không khả dụng.", e);
        }
    }
}
