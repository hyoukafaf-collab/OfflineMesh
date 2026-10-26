Giao thức: biến thế https + UDP + Meshnode
Gói tin: 2 gói
    Gói đầu tiên 34 byte header (+ data): mục đích BLE thường có giới hạn 20 byte, tuy có thể xin thêm nhưng bị hạn chế -> header phải cố gắng nhỏ nhất có thể
    Gói sau đó 2 byte header + data: header nhỏ nhất có thể + data nhiều nhất có thể    
    Định dạng gói tin:
        
        /** Cho tất cả các gói tin **/
        Bit 0 (bit đầu tiên): = 1 -> gói tin đầu tiên chứa thông tin, = 2 -> gói tin tiếp theo
        15 bit tiếp theo: msgId : mã định danh gói tin -> tăng dần và vòng lại khi khi hết 15 bit
        
        /** Dành riêng cho gói tin đầu **/
        1 byte tiếp: ver : phiên bản
        1 byte tiếp: type : loại dũ liệu TEXT(0)
        1 byte tiếp: ttl : thời gian sống
        1 byte tiếp: total : tổng số frame cho tin nhắn hiện tại
        8 byte tiếp: src : mã định danh nguồn
        8 byte tiếp: dst : mã định danh đích
        12 byte cuối: nonce : mã ngẫu nhiên

        /** phần chung **/
        data
    
    Phương thức mã hóa: 
        src dùng để xác định người truyền tin (chữ kí công khai được lưu trong danh bạn ghim khóa)
        dst xác định người cần gửi chính xác
        dst + nonce -> khóa chung cho toàn bộ tin nhắn đó
Truyền thông không tin cậy: thay vào đó là thời gian sống trong bộ đệm lưu trữ người dùng (khoảng 2 ngày)
                        + ACK cho phép báo tin đã được nhận để không truyền lại nhiều lần trong thời gian sống
                        + số bản tin phát lại giới hạn hạn chế gửi nhiều không kiểm soát
                        + ttl giảm đi mỗi khi gửi tới người mới giảm độ sâu truyền tin
Dạng Meshnode truyền cho tất cả mọi người xung quanh nếu có thể

Quá trình tạo khóa:
    B1: Khi cài đặt ứng dụng, chạy lần đầu:
        -> Tạo một khóa bí mật của ứng dụng (khóa ứng dụng) và lưu trong KeyStore nhằm bảo mật tất cả các dữ liệu lưu trong file
            Khóa bí mật được tạo từ hàm sinh khóa cặp với hàm sinh khóa cặp trên đường cong "secp256r1"
            Không gian khóa bí mật lên tới 2^256 đủ lớn để xác suất 2 người trùng nhau coi như không thể
        -> Chạy newPairKey() trong Crypto.kt để tạo cặp khóa công khai và khóa bí mật của bản thân
        -> tạo danh tính cho bản thân và lưu trong đối tượng Identity, khóa bí mật được mã hóa bởi khóa ứng dụng
        -> Lưu danh tính và trong file identity.bin
    B2: Từ khóa công khai 65 byte tạo đinh danh khi gửi (8 byte) và vân tay (10 byte) qua hàm băm bảo mật không toàn vẹn
    B3: Khi nhận được khóa công khai từ người khác tạo khóa chung giữa 2 người bằng ECDH (mã hóa eliptic)
        -> Tạo khóa chung là một điểm trên đường elip
        -> Băm bảo mật toàn vẹn khóa chung làm mịn qua khdf (theo khuyến nghị) cùng tham số đầu vào -> 2 bên nhận được cùng 1 khóa
    B4: Tạo nonce cho bản tin (tương đương tham số IV trong mã hóa DES/AES), và khóa chung
        -> Tạo tiền dữ liệu qua hàm aad() với các thông số ở phần header đảm bảo header không bị chỉnh sửa
        -> Mã hóa tin nhắn bằng AES ở chế độ GCM với key = khóa chung, IV = nonce, dữ liệu mã hóa bổ sung = dữ liệu aad() 
            => sinh ra bản mã cho dữ liệu + 16 byte thẻ xác thực (thẻ này phụ thuộc vào 4 yếu tố trên qua hàm băm một chiều -> chỉnh sửa là nhận ra ngay)
    B5: Kiểm tra nhanh trong danh bạ định danh những người có cùng id = src (8 byte), sau đó thử khóa chung với từng người một  
        -> Giải mã bản mã với tham số cho việc giải mã giống hệt như tham số phần mã hóa (khóa chung, nonce, add())
        -> Giải mã được bản mã sau đó lấy bản rõ cùng với các tham số trước đó để qua hàm băm tạo khóa thẻ xác thực
        -> So sánh khóa thẻ xác thực được tạo ra với thẻ 16 byte cuối xem có trùng khớp hay không
        -> Nếu khớp đảm bảo người nhận đúng; không khớp sai người nhận, bỏ qua
            /// Mục đích src được thu ngắn lại đảm bảo phần header nhỏ hơn (so với việc lấy 65 byte khóa công khai làm định danh)
            /// Đánh đổi bằng việc thử giải mã trên nhiều người hơn (không gian id chỉ 2^64 ~ nếu có 5 tỉ thiết bị thì xác suất trùng là 1/2)

