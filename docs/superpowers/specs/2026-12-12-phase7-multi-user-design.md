# Spec phase 7: Nhiều người dùng

Ngày: 2026-12-12 · Phụ thuộc: phase 5 · Trạng thái: chờ duyệt

## Mục tiêu

Nhiều người cùng một workspace:
- mời thành viên bằng link, có phân vai trò;
- một người thuộc được nhiều workspace;
- thấy nhau đi lại trong văn phòng;
- Spring chạy được nhiều instance mà sự kiện vẫn tới đủ mọi trình duyệt.

## Phạm vi và thiết kế

**1. Mời thành viên** (Flyway `V5__invites.sql`: `invites(id, workspace_id, email, role, token_hash, invited_by, expires_at, accepted_at, created_at)`)
- `POST /api/members/invites {email, role}` (chỉ owner) trả 201 `{inviteUrl}`.
  - Token là 32 byte ngẫu nhiên base64url; DB chỉ lưu SHA-256 của token; hết hạn sau 7 ngày.
  - Không gửi email ở MVP: owner tự copy link `/#/invite/<token>`.
- `GET /api/invites/{token}` (công khai) trả `{workspaceName, email, existingUser}`. Hết hạn hoặc đã dùng thì 410.
- `POST /api/invites/{token}/accept`:
  - User mới gửi `{displayName, password}` (≥ 8 ký tự).
  - User đã có gửi `{password}` và phải khớp mật khẩu.
  - Kết quả là thêm membership, đánh dấu `accepted_at`, trả token đăng nhập.
- `GET /api/members`, `PATCH /api/members/{userId} {role}`, `DELETE /api/members/{userId}`: chỉ owner. Không được hạ quyền hay xoá owner cuối cùng (409).

**2. Phân quyền**

| Hành động | owner | member |
|---|---|---|
| Xem văn phòng, giao việc, huỷ task của mình | ✓ | ✓ |
| Huỷ task của người khác | ✓ | |
| Duyệt / từ chối | ✓ | chỉ task mình tạo, hoặc task con của task đó |
| Tạo, sửa, xoá agent; quản lý kết nối; quản lý thành viên | ✓ | |

Không đủ quyền thì trả 403 `{"error":"Bạn không có quyền thực hiện thao tác này"}`.

**3. Nhiều workspace**
- `POST /api/workspaces {name}`: người tạo thành owner. Seed thêm 3 agent mặc định như phase 1–2.
- `GET /api/workspaces`.
- REST nhận header `X-Workspace-Id`; WS nhận `?workspace=`. Thiếu thì dùng workspace sớm nhất. Không phải thành viên thì trả 403.
- `/api/me` trả thêm danh sách `workspaces`.
- Web: ô chọn workspace ở đầu thanh bên; lựa chọn lưu ở `localStorage["vo.workspace"]`.

**4. Hiện diện (presence)**
- Client gửi qua WS `{type:"PRESENCE", x, z, rotY}`, tối đa 10 lần mỗi giây; server bỏ phần vượt.
- Server phát tới các phiên khác cùng workspace:
  - `USER_PRESENCE {userId, displayName, avatarColor, x, z, rotY}`;
  - `USER_LEFT {userId}` khi người đó không còn phiên nào.
- `SNAPSHOT` thêm `users` (những người đang có mặt). Không lưu vào DB.
- Web: vẽ avatar người khác (`CH_Agent`, màu áo theo `users.avatar_color`, cột mới mặc định `#c8a88f`), có thẻ tên. Vị trí nội suy trong 100 ms.

**5. Fan-out nhiều instance**
- Thay fan-out trong bộ nhớ bằng Postgres `LISTEN/NOTIFY` trên kênh `office_events`, payload `{"ws":"<uuid>","id":"<eventId>"}`.
  Mỗi instance đọc sự kiện theo id rồi gửi cho các phiên của mình.
- Presence đi qua kênh `office_presence`, payload chứa luôn thông tin hiện diện (nhỏ hơn 8 KB).
- Mỗi instance giữ một kết nối JDBC riêng để `LISTEN`; mất kết nối thì kết nối lại và log cảnh báo.

## Tiêu chí nghiệm thu

1. Owner mời B; B mở link, đặt mật khẩu và vào đúng workspace.
2. Hai trình duyệt nhìn thấy nhau đi lại. B giao việc thì cả hai thấy sự kiện. B không duyệt được task của owner (403), nhưng duyệt được task của chính mình.
3. B tạo workspace riêng và chuyển qua lại; sự kiện không lẫn giữa các workspace.
4. Chạy 2 instance backend sau một proxy round-robin (`docker compose --scale backend=2` cộng service `caddy`): trình duyệt nối vào instance nào cũng nhận đủ sự kiện.
5. Test xanh.
