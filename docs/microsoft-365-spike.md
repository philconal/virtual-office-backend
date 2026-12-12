# Spike Microsoft 365 cho người thật (VIRT-73, phase 9 bước 6)

Ngày: 2026-12-13. Nguồn: tài liệu Microsoft Graph v1.0 trên learn.microsoft.com (link ở cuối). Mục này chốt những gì
VIRT-74 (kết nối, liên kết, trang đồng ý) và VIRT-75 (poller) dựa vào. Những điểm khác mục 8 của thiết kế phase 9 được
đánh dấu **[khác thiết kế]**.

## 1. Quyền cần IT duyệt một lần (admin consent)

| Quyền | Loại | Dùng cho |
|---|---|---|
| `Presence.Read.All` | Application | `POST /communications/getPresencesByUserId` |
| `Calendars.ReadBasic` | Application | `POST /users/{id}/calendar/getSchedule` (rảnh/bận) |
| `User.Read.All` | Application | Tìm người theo email khi owner liên kết agent **[khác thiết kế: thiết kế chưa có quyền này]** |
| `openid`, `profile` | Delegated | Trang đồng ý: đăng nhập để lấy `oid`/`tid` (`oid` chỉ có khi xin `profile`) |

- Tên quyền lịch là `Calendars.ReadBasic`, **không có hậu tố `.All`** **[khác thiết kế]**. Trang getSchedule ghi
  `Calendars.ReadBasic` là quyền tối thiểu; trang hướng dẫn free/busy lại ghi `Calendars.Read`. Dùng `Calendars.ReadBasic`;
  nếu tenant thử trả 403 thì chuyển sang `Calendars.Read` và ghi lại ở đây.
- `User.ReadBasic.All` chỉ có dạng delegated; app đọc danh bạ bằng application thì tối thiểu là `User.Read.All`.
  Tra theo email: `GET /users/{upn}` (thường email = UPN); không khớp thì `GET /users?$filter=mail eq '<email>'`
  (chưa xác nhận trên tenant thật, cần header `ConsistencyLevel: eventual` nếu dùng toán tử nâng cao).
- Không xin `offline_access`, không lưu token delegated: trang đồng ý chỉ cần id_token một lần.
- Admin cấp sẵn consent cho `openid profile` lúc đăng ký app thì người dùng không bị chặn khi tenant tắt user consent.

## 2. Presence

- `POST /communications/getPresencesByUserId`, body `{"ids": [<object id>...]}`, **tối đa 650 id mỗi lần**.
- Giới hạn: trang API ghi 1.500 request / 30 giây / app / tenant (trang throttling ghi 10.000; lấy số thấp hơn).
  Poller 1 lần / 60 giây theo lô thì cách xa giới hạn; vẫn tôn trọng `429` + `Retry-After`.
- Kết quả mỗi người: `availability`, `activity`, `outOfOfficeSettings.isOutOfOffice`.
- Chuẩn hoá (thứ tự ưu tiên từ trên xuống):

| Điều kiện | `person_status.availability` |
|---|---|
| `outOfOfficeSettings.isOutOfOffice = true` hoặc `activity = OutOfOffice` | `out_of_office` |
| `InAMeeting`, `Presenting` | `in_meeting` |
| `DoNotDisturb`, `Focusing` | `dnd` |
| `Busy`, `InACall` | `busy` |
| `Available` | `available` |
| `Away`, `BeRightBack` | `away` |
| `Offline` | `offline` |
| `PresenceUnknown`, giá trị lạ | `unknown` |

- Không lưu `statusMessage`, `workLocation` (ngoài phạm vi đồng ý).

## 3. Rảnh/bận

- `POST /users/{id}/calendar/getSchedule`, body `schedules` (email), `startTime`, `endTime`, `availabilityViewInterval`.
  **Tối đa 20 người mỗi lần** **[khác thiết kế: lô 20, không phải lô presence 650]**, khoảng thời gian < 62 ngày
  (8 giờ tới là đủ). Gọi qua mailbox bất kỳ trong tenant (dùng chính người đầu lô).
- Giới hạn Outlook: 10.000 request / 10 phút / app / mailbox, **tối đa 4 request song song** → poller gọi tuần tự từng lô.
- `scheduleItems[].status ∈ {free, tentative, busy, oof, workingElsewhere, unknown}`.
  - `busy_until` = hết khối liền nhau các mục `busy`/`oof` đang diễn ra; `next_busy_at` = đầu mục `busy`/`oof` kế tiếp.
  - `tentative`, `workingElsewhere` không tính là bận (người đó vẫn có thể trả lời).
- Graph **có thể trả `subject` và `location`** (sự kiện không riêng tư, lịch cho phép xem). Code phải bỏ hai trường này
  ngay lúc đọc: không lưu, không log, không gửi qua sự kiện (đúng cam kết "không lưu tiêu đề" ở thiết kế).
- Mỗi người không tra được thì getSchedule trả một mục báo lỗi trong lô, không hỏng cả lô → `unknown` cho riêng người đó.

## 4. Trang đồng ý: đăng nhập xác minh

- Luồng authorization code + PKCE trên authority **một tenant** `https://login.microsoftonline.com/{tenantId}/v2.0`,
  scope `openid profile`, có `state` (gắn token đồng ý) và `nonce`.
- Redirect URI đăng ký trong app: `https://<api host>/api/people/consent/callback` (nằm dưới `/api/*`, không mở thêm
  đường public trên edge).
- Kiểm id_token: chữ ký theo JWKS của tenant, `iss`, `aud = client id`, `nonce`, hạn. Rồi so
  **`tid` = tenant của kết nối và `oid` = `person_links.aad_object_id`**. `oid` bất biến giữa các app trong một tenant
  (`sub` thì không), nên so `oid` + `tid`, không so email.
- Lệch `oid` → báo "tài khoản đăng nhập không phải người được mời", liên kết vẫn `pending`.

## 5. Thu hẹp phạm vi (khi IT muốn)

- Quyền application mặc định đọc mọi người trong tenant. Ta chỉ gọi cho liên kết `accepted`, nhưng IT có thể đòi giới hạn
  ở phía Microsoft.
- Exchange **RBAC for Applications** (thay Application Access Policy) giới hạn lịch theo nhóm mailbox, nhưng chỉ có role
  `Application Calendars.Read` (không có ReadBasic). Khi đó dùng role này thay cho quyền Entra, và phải gỡ quyền Entra toàn
  tenant (hai nguồn quyền cộng dồn). Áp dụng mất 30 phút – 2 giờ.
- Presence không có cơ chế giới hạn tương tự. Ghi vào runbook để trả lời IT.

## 6. Tenant thử: chưa dựng (cần owner)

Spike này cần owner tạo tenant thử, vì việc đó cần tài khoản Microsoft và quyền admin; Claude không làm thay được. Các bước:

1. Tạo tenant: Microsoft 365 Developer Program (sandbox E5) hoặc bản dùng thử Microsoft 365 Business.
2. Entra admin center → App registrations → New: single tenant, redirect URI Web như mục 4.
3. API permissions: thêm 3 quyền application ở mục 1 + `openid`, `profile`. Bấm **Grant admin consent**.
4. Certificates & secrets → client secret. Gửi tenant id, client id, secret qua kênh an toàn
   (sẽ nhập ở kết nối `microsoft`, mã hoá bằng `MASTER_KEY`).
5. Tạo 2 người dùng thử có giấy phép Teams + Exchange.

Cho tới khi có tenant, VIRT-74/75 phát triển và test bằng provider giả (`meta.fake=true`) và mock HTTP Graph theo đúng
hình dạng ở trên. Nghiệm thu thật trên tenant nằm ở VIRT-79.

## 7. Cập nhật cần cho mục 8 của thiết kế phase 9

- Quyền lịch: `Calendars.ReadBasic` (bỏ `.All`). Thêm `User.Read.All` cho tìm theo email.
- Poller lịch: lô 20 người, tuần tự, tối đa 4 request song song mỗi mailbox.
- Bỏ `subject`/`location` ngay khi đọc getSchedule.
- Trang đồng ý so `oid` + `tid`.

## Nguồn

- getPresencesByUserId: https://learn.microsoft.com/en-us/graph/api/cloudcommunications-getpresencesbyuserid?view=graph-rest-1.0
- presence: https://learn.microsoft.com/en-us/graph/api/resources/presence?view=graph-rest-1.0
- getSchedule: https://learn.microsoft.com/en-us/graph/api/calendar-getschedule?view=graph-rest-1.0
- free/busy: https://learn.microsoft.com/en-us/graph/outlook-get-free-busy-schedule
- scheduleItem: https://learn.microsoft.com/en-us/graph/api/resources/scheduleitem?view=graph-rest-1.0
- user get/list: https://learn.microsoft.com/en-us/graph/api/user-get?view=graph-rest-1.0
- throttling: https://learn.microsoft.com/en-us/graph/throttling-limits
- id token claims: https://learn.microsoft.com/en-us/entra/identity-platform/id-token-claims-reference
- RBAC for Applications: https://learn.microsoft.com/en-us/exchange/permissions-exo/application-rbac
