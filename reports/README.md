# Báo cáo và minh chứng của nhóm

Mỗi thành viên lưu báo cáo và minh chứng trong một thư mục riêng:

| Thành viên | Thư mục | Nội dung phụ trách theo Thẻ 1 |
|---|---|---|
| Quân | [Quan/](Quan/) | Truy vấn, danh sách sơ đồ và database |
| Mạnh | [Manh/](Manh/) | Cache và chia sẻ sơ đồ |
| Trang | [Trang/](Trang/) | JSON, lịch sử phiên bản và môi trường triển khai |
| Phong | [Phong/](Phong/) | Xác thực, bảo mật và giám sát |

## Cách nộp báo cáo

- Mỗi người tạo `README.md` trong thư mục của mình, trình bày thay đổi đã làm, kết quả kiểm thử, số đo trước/sau, điều kiện đo và giới hạn của kết quả.
- Đặt notebook Kaggle (`.ipynb`), CSV/HTML hoặc ZIP kết quả của mình trong cùng thư mục. Notebook dùng làm minh chứng cần lưu output của lượt chạy thực tế.
- Đặt tên tệp rõ kịch bản, phiên bản trước/sau, mức tải và lần đo. Giữ số liệu gốc để có thể đối chiếu với báo cáo.
- Với minh chứng đã có ở nơi khác trong repository, dùng liên kết tương đối từ README thay vì sao chép thêm.
- Chỉ thêm và commit các tệp báo cáo cần thiết của mình. Không đưa thư mục build, database, môi trường Python hoặc token đăng nhập vào bộ minh chứng.

Ví dụ cấu trúc:

```text
reports/
├── README.md
├── Quan/
│   ├── README.md
│   ├── DiagramIO_Quan_Listing_Benchmark.ipynb
│   └── DiagramIO_Quan_Benchmark_Results.zip  (bổ sung sau khi tải từ Kaggle)
├── Manh/
├── Trang/
└── Phong/
```

Các thư mục `Manh`, `Trang`, `Phong` hiện có `.gitkeep` để Git lưu cấu trúc; mỗi người có thể bỏ tệp này khi thêm báo cáo của mình. Notebook hiện đặt trong `Quan` là bản nguồn chưa có output; cần thay bằng bản đã chạy để hoàn thiện minh chứng HTTP.
