# Email OTP (dùng chung)

Xác thực bằng mã 6 số gửi qua email, dùng cho mọi tính năng cần xác nhận lại người dùng.

## Luồng
1. `POST /users/me/otp/request {purpose}` → Core tạo mã, lưu dạng HMAC trong Redis (5 phút) rồi gọi `hs-notification-service` `POST /internal/otp-email` để gửi ngay. Notification không lưu mã, không đưa vào hộp thông báo, không ghi log.
2. `POST /users/me/otp/verify {purpose, code}` → mã đúng thì trả `grant` (5 phút, dùng được nhiều lần trong thời hạn).
3. Endpoint được bảo vệ nhận header `X-Otp-Grant` và gọi `OtpService.requireGrant(userId, purpose, grant)` (chặn) hoặc `hasGrant(...)` (che dữ liệu).

## Giới hạn
Gửi lại cách nhau 60 giây, tối đa 5 mã mỗi giờ, nhập sai tối đa 5 lần rồi phải xin mã mới. Mã lỗi: 2601 sai/hết hạn, 2602 gửi quá nhanh, 2603 quá số lần gửi, 2604 sai quá nhiều, 2605 thiếu email, 2606 không gửi được email, 2607 cần OTP.

## Thêm một tính năng mới
1. Thêm một giá trị vào `OtpPurpose` (kèm câu hiển thị trong email).
2. Trong controller cần bảo vệ: nhận `@RequestHeader("X-Otp-Grant")` và gọi `requireGrant`.
3. Web/Admin: `useOtpGate("PURPOSE")` + `withGrant(grant => api(grant))`. Mobile: `useOtpGate('PURPOSE')` trong `src/hooks`. Thêm purpose vào `OtpPurpose` của `otp.service.ts` / `otpApi.ts`.

## Đang áp dụng
`VIEW_SENSITIVE_INFO`: `GET /users/me/kyc/details` (trả dữ liệu che nếu chưa có grant) và `GET /bank-accounts/{id}/reveal`.

## Cấu hình
Core cần `NOTIFICATION_SERVICE_URL` (mạng Docker: `http://hs-notification-service:8085`). Dùng chung `GATEWAY_INTERNAL_SECRET` với notification-service. Notification cần `MAIL_RESEND_API_KEY` để gửi email; thiếu thì Core báo lỗi 2606.
