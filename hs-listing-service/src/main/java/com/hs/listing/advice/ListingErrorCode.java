package com.hs.listing.advice;

import com.hs.common.advice.entity.AppException;
import lombok.Getter;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;

@Getter
public enum ListingErrorCode implements AppException.ErrorCode {
    REPORT_PENDING(4108, "Bạn đã báo cáo tin này. Quản trị viên đang xem xét.", HttpStatus.CONFLICT),
    REPORT_DECIDED(4109, "Báo cáo này đã được xử lý.", HttpStatus.CONFLICT),
    LISTING_NOT_FOUND(4001, "Listing not found", HttpStatus.NOT_FOUND),
    LISTING_FORBIDDEN(4002, "You do not have permission to access this listing", HttpStatus.FORBIDDEN),
    INVALID_LISTING_STATUS_TRANSITION(4003, "Invalid listing status transition", HttpStatus.CONFLICT),
    LISTING_LOCKED_BY_VIOLATION(4004, "Listing is locked because of a violation", HttpStatus.CONFLICT),
    LISTING_HAS_ACTIVE_CONTRACT(4005, "Tin đã cho thuê qua HomeSpace, không thể chỉnh sửa hoặc gửi duyệt lại", HttpStatus.CONFLICT),
    MODERATION_REASON_REQUIRED(4006, "A moderation reason is required", HttpStatus.BAD_REQUEST),
    LISTING_ALREADY_REVIEWED(4007, "Listing has already been reviewed", HttpStatus.CONFLICT),
    LISTING_VERSION_CONFLICT(4008, "Listing was changed by another request", HttpStatus.CONFLICT),
    LISTING_AUTHENTICATION_REQUIRED(4009, "Authentication is required", HttpStatus.UNAUTHORIZED),
    LISTING_OWNER_NOT_FOUND(4010, "Listing owner not found", HttpStatus.NOT_FOUND),
    LISTING_QUOTA_EXHAUSTED(4013, "No publication uses remain", HttpStatus.CONFLICT),
    MEMBERSHIP_RESERVATION_REQUIRED(4014, "Publication reservation is missing", HttpStatus.CONFLICT),
    MEMBERSHIP_INVALID_TIER(4015, "Invalid membership tier", HttpStatus.BAD_REQUEST),
    MEMBERSHIP_DOWNGRADE_NOT_ALLOWED(4016, "Membership downgrade is not available", HttpStatus.CONFLICT),
    MEMBERSHIP_ORDER_STALE(4017, "Membership order is no longer eligible for activation", HttpStatus.CONFLICT),
    MEMBERSHIP_ORDER_PENDING(4018, "A membership checkout is already pending", HttpStatus.CONFLICT),
    MEMBERSHIP_ORDER_NOT_FOUND(4019, "Membership order not found", HttpStatus.NOT_FOUND),
    MEMBERSHIP_PROVIDER_UNAVAILABLE(4080, "Payment provider is unavailable", HttpStatus.BAD_REQUEST),
    MEMBERSHIP_SAME_TIER_ACTIVE(4082, "Gói này đang còn lượt đăng tin; chỉ được mua lại khi đã dùng hết lượt.", HttpStatus.CONFLICT),
    MEMBERSHIP_RECENTLY_PAID(4084, "Bạn vừa thanh toán gói này. Nếu vẫn muốn mua thêm, hãy xác nhận lại.", HttpStatus.CONFLICT),
    MEMBERSHIP_ADDON_QUANTITY_INVALID(4083, "Số lượt mua thêm phải từ 1 đến 10.", HttpStatus.BAD_REQUEST),
    MEMBERSHIP_PROVIDER_NOT_CONFIGURED(4081, "SePay chưa được cấu hình để nhận thanh toán. Vui lòng liên hệ quản trị viên.", HttpStatus.SERVICE_UNAVAILABLE),
    LISTING_PUBLICATION_WINDOW_ENDED(
            4011,
            "Publication period has ended, submit the listing for review again",
            HttpStatus.CONFLICT),
    LISTING_RENTED_EXTERNALLY(4012, "Tin đã cho thuê ngoài hệ thống, không thể chỉnh sửa hoặc gửi duyệt lại", HttpStatus.CONFLICT),
    APPOINTMENT_NOT_FOUND(4020, "Viewing appointment not found", HttpStatus.NOT_FOUND),
    APPOINTMENT_FORBIDDEN(4021, "You do not have permission to perform this appointment action", HttpStatus.FORBIDDEN),
    CANNOT_BOOK_OWN_LISTING(4022, "You cannot book a viewing appointment for your own listing", HttpStatus.BAD_REQUEST),
    APPOINTMENT_ALREADY_EXISTS(4023, "You already have an active viewing appointment for this listing", HttpStatus.CONFLICT),
    SLOT_ALREADY_BOOKED(4024, "This time slot has already been booked and confirmed", HttpStatus.CONFLICT),
    DAY_NOT_AVAILABLE(4025, "The owner does not accept viewings on this day of the week", HttpStatus.BAD_REQUEST),
    SLOT_NOT_AVAILABLE(4026, "The selected time is outside the owner's available viewing slots", HttpStatus.BAD_REQUEST),
    INVALID_APPOINTMENT_TIME(4027, "Invalid appointment time. Appointments must be booked in advance", HttpStatus.BAD_REQUEST),
    INVALID_APPOINTMENT_STATUS(4028, "Invalid appointment status for this action", HttpStatus.CONFLICT),
    RESCHEDULE_ALREADY_REQUESTED(4029, "A reschedule request is already pending review", HttpStatus.CONFLICT),
    LISTING_NOT_AVAILABLE_FOR_VIEWING(4030, "This listing is not currently available for viewing appointments", HttpStatus.BAD_REQUEST),
    APPOINTMENT_AI_QUERY_INVALID(4031, "Invalid appointment query parameters", HttpStatus.BAD_REQUEST),
    RENTAL_REQUEST_NOT_FOUND(4040, "Rental request not found", HttpStatus.NOT_FOUND),
    RENTAL_REQUEST_FORBIDDEN(4041, "You do not have permission to access this rental request", HttpStatus.FORBIDDEN),
    CANNOT_RENT_OWN_LISTING(4042, "You cannot submit a rental request for your own listing", HttpStatus.BAD_REQUEST),
    RENTAL_REQUEST_ALREADY_EXISTS(4043, "You already have an active rental request for this listing", HttpStatus.CONFLICT),
    LISTING_NOT_AVAILABLE_FOR_RENT(4044, "This listing is not currently available for rental requests", HttpStatus.CONFLICT),
    INVALID_RENTAL_REQUEST_STATUS(4045, "Invalid rental request status for this action", HttpStatus.CONFLICT),
    LISTING_ALREADY_RESERVED(4046, "This listing is currently reserved by another renter", HttpStatus.CONFLICT),
    OCCUPANT_LIMIT_EXCEEDED(4047, "Occupant count exceeds maximum allowed for this listing", HttpStatus.BAD_REQUEST),
    MOTORBIKE_PARKING_NOT_ALLOWED(4048, "Motorbike parking is not allowed for this listing", HttpStatus.BAD_REQUEST),
    CAR_PARKING_NOT_ALLOWED(4049, "Car parking is not allowed for this listing", HttpStatus.BAD_REQUEST),
    MOTORBIKE_CAPACITY_EXCEEDED(4050, "Motorbike parking capacity exceeded for the selected period", HttpStatus.CONFLICT),
    CAR_CAPACITY_EXCEEDED(4051, "Car parking capacity exceeded for the selected period", HttpStatus.CONFLICT),
    PARKING_CAPACITY_CHANGED(4052, "Parking capacity cannot be reduced below current active reservations", HttpStatus.BAD_REQUEST),
    RENTAL_ESTIMATE_INVALID(4053, "Rental estimate parameters are invalid", HttpStatus.BAD_REQUEST),
    RESERVATION_POLICY_ACCEPTANCE_REQUIRED(4054, "Bạn cần đồng ý điều kiện giữ chỗ trước khi gửi yêu cầu thuê.", HttpStatus.BAD_REQUEST),
    RENTAL_PAYMENT_NOT_FOUND(4060, "Rental payment not found", HttpStatus.NOT_FOUND),
    RENTAL_PAYMENT_FORBIDDEN(4061, "You do not have permission to perform this payment action", HttpStatus.FORBIDDEN),
    RENTAL_PAYMENT_EXPIRED(4062, "Rental payment has expired", HttpStatus.CONFLICT),
    RENTAL_PAYMENT_NOT_ALLOWED(4063, "Rental payment is not allowed in current state", HttpStatus.CONFLICT),
    RENTAL_PAYMENT_ALREADY_COMPLETED(4064, "Rental payment has already been completed", HttpStatus.CONFLICT),
    RENTAL_PAYMENT_INVALID_AMOUNT(4065, "Rental payment amount is invalid", HttpStatus.UNPROCESSABLE_ENTITY),
    RENTAL_REQUEST_ALREADY_PAID(4066, "Rental request has already been paid and cannot be cancelled or rejected normally", HttpStatus.CONFLICT),
    BRANCH_CHARGES_INCOMPLETE(4070, "Biểu phí chi nhánh chưa hoàn chỉnh. Vui lòng cập nhật đầy đủ biểu phí chi nhánh trước khi đăng tin.", HttpStatus.BAD_REQUEST),
    BRANCH_COVER_IMAGE_INVALID(4071, "Ảnh bìa chi nhánh không hợp lệ hoặc chưa sẵn sàng", HttpStatus.BAD_REQUEST),
    CITY_REQUIRED(4072, "Chọn tỉnh/thành phố trước khi tìm tin. Không hỗ trợ tìm toàn quốc.", HttpStatus.BAD_REQUEST),
    BRANCH_LAYOUT_INVALID(4073, "Sơ đồ chi nhánh không hợp lệ", HttpStatus.BAD_REQUEST),
    BRANCH_LAYOUT_STALE(4074, "Sơ đồ đã được thay đổi ở nơi khác. Vui lòng tải lại rồi áp dụng lại thay đổi.", HttpStatus.CONFLICT),
    BRANCH_ROOM_IN_USE(4075, "Phòng còn hợp đồng hiệu lực hoặc khách đang giữ chỗ", HttpStatus.CONFLICT),
    BRANCH_HAS_CONTRACT_LINKS(4076, "Chi nhánh còn hợp đồng đang gắn. Hãy gỡ liên kết hợp đồng trước khi xóa chi nhánh.", HttpStatus.CONFLICT),
    BRANCH_ROOM_NOT_ASSIGNABLE(4077, "Ô trống không nhận liên kết", HttpStatus.BAD_REQUEST),
    LISTING_BRANCH_MISMATCH(4078, "Tin đăng không thuộc chi nhánh này. Hãy đổi chi nhánh của tin trước.", HttpStatus.CONFLICT),
    LISTING_ALREADY_IN_ROOM(4079, "Tin đăng đang gắn phòng khác. Hãy gỡ khỏi phòng đó trước.", HttpStatus.CONFLICT),
    BRANCH_ROOM_STATUS_CONFLICT(4090, "Trạng thái thuê ngoài/sửa chữa mâu thuẫn với lượt thuê đang có ở phòng này.", HttpStatus.CONFLICT),
    LISTING_ROOM_INVALID(4091, "Phòng được chọn không hợp lệ hoặc không còn trong sơ đồ chi nhánh. Chỉ được gắn phòng khi tạo tin mới; vui lòng chọn lại phòng.", HttpStatus.BAD_REQUEST),
    BRANCH_ASSIGNMENT_INVALID(4092, "Yêu cầu liên kết phòng không hợp lệ", HttpStatus.BAD_REQUEST),
    BRANCH_LAYOUT_LINKS_CHANGED(4093, "Các liên kết tin đăng/hợp đồng của phòng bị bỏ đã thay đổi so với lúc bạn xem. Vui lòng tải lại rồi xác nhận lại.", HttpStatus.CONFLICT),
    PRICE_NEGOTIATION_NOT_FOUND(4100, "Không tìm thấy đề xuất giá.", HttpStatus.NOT_FOUND),
    PRICE_NEGOTIATION_FORBIDDEN(4101, "Bạn không có quyền thao tác với đề xuất giá này.", HttpStatus.FORBIDDEN),
    PRICE_NEGOTIATION_NOT_ALLOWED(4102, "Tin đăng này không nhận thương lượng giá.", HttpStatus.CONFLICT),
    PRICE_NEGOTIATION_ALREADY_EXISTS(4103, "Bạn đã có một đề xuất giá đang chờ chủ nhà phản hồi cho tin đăng này.", HttpStatus.CONFLICT),
    PRICE_NEGOTIATION_AMOUNT_INVALID(4104, "Mức giá đề xuất không hợp lệ.", HttpStatus.BAD_REQUEST),
    INVALID_PRICE_NEGOTIATION_STATUS(4105, "Đề xuất giá không còn ở trạng thái chờ phản hồi.", HttpStatus.CONFLICT),
    PRICE_NEGOTIATION_PRICE_CHANGED(4106, "Giá của tin đăng đã thay đổi, đề xuất này không còn thấp hơn giá hiện tại.", HttpStatus.CONFLICT),
    PRICE_NEGOTIATION_PENDING(4107, "Tin còn đề xuất giá đang chờ. Hãy chấp nhận hoặc từ chối hết trong Yêu cầu thuê > Đề xuất giá trước.", HttpStatus.CONFLICT);

    private final int code;
    private final String message;
    private final HttpStatusCode statusCode;

    ListingErrorCode(int code, String message, HttpStatusCode statusCode) {
        this.code = code;
        this.message = message;
        this.statusCode = statusCode;
    }
}
