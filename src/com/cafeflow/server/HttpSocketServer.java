package com.cafeflow.server;

import com.cafeflow.common.model.CafeStateSnapshot;
import com.cafeflow.common.model.DashboardReport;
import com.cafeflow.common.model.OrderItemStatus;
import com.cafeflow.common.model.PaymentMethod;
import com.cafeflow.common.model.Role;
import com.cafeflow.common.model.SelectedOption;
import com.cafeflow.common.model.UserAccount;
import com.cafeflow.common.protocol.ProtocolPayloads.CancelItemRequest;
import com.cafeflow.common.protocol.ProtocolPayloads.CreateOrderRequest;
import com.cafeflow.common.protocol.ProtocolPayloads.CustomerJoinResult;
import com.cafeflow.common.protocol.ProtocolPayloads.LoginResult;
import com.cafeflow.common.protocol.ProtocolPayloads.OrderItemDraft;
import com.cafeflow.common.protocol.ProtocolPayloads.ProcessPaymentRequest;
import com.cafeflow.common.protocol.ProtocolPayloads.TransferTableRequest;
import com.cafeflow.common.protocol.ProtocolPayloads.UpdateItemStatusRequest;
import com.cafeflow.common.protocol.PushEventType;
import com.cafeflow.common.util.LanAddressUtil;
import com.cafeflow.common.util.QrCodeGenerator;
import com.cafeflow.common.util.SimpleJson;
import com.cafeflow.common.util.VietQrUtil;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Cổng HTTP Web Server đa tuyến cài đặt trực tiếp trên java.net.ServerSocket & Socket
 * (Bài 2 luồng I/O, Bài 3 đa tuyến, Bài 4 URL/InetAddress, Bài 5 TCP Socket/ServerSocket).
 * Phục vụ:
 * - Quét mã QR gọi món tại bàn trên điện thoại khách (khóa độc quyền theo thiết bị)
 * - Web POS cho Nhân viên & Admin đăng nhập từ thiết bị khác
 * - Trang in 12 thẻ mã QR để bàn
 */
public class HttpSocketServer {
    private static final int MAX_HEADER_BYTES = 32 * 1024;
    private static final int MAX_BODY_BYTES = 1024 * 1024;

    private final CafeStore store;
    private final TcpServerEngine tcpServer;
    private final int requestedPort;
    private final String fallbackHost;
    private final ServerEventListener listener;
    private final AtomicInteger workerSeq = new AtomicInteger(0);
    private final AtomicLong totalHttpRequests = new AtomicLong(0);

    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running = false;
    private volatile String publicBaseUrl;

    public HttpSocketServer(
            CafeStore store,
            TcpServerEngine tcpServer,
            int requestedPort,
            String initialHost,
            ServerEventListener listener) {
        this.store = store;
        this.tcpServer = tcpServer;
        this.requestedPort = requestedPort;
        this.fallbackHost = (initialHost == null || initialHost.isBlank())
                ? LanAddressUtil.detectPreferredLanIp()
                : initialHost.trim();
        this.listener = listener;
        this.publicBaseUrl = "";
    }

    public void start() throws IOException {
        if (running) {
            return;
        }
        try {
            serverSocket = new ServerSocket(requestedPort);
        } catch (IOException portBusy) {
            if (requestedPort != 0) {
                serverSocket = new ServerSocket(0);
                log("HTTP", "Cổng " + requestedPort + " đang bận, tự chuyển sang cổng " + serverSocket.getLocalPort());
            } else {
                throw portBusy;
            }
        }
        running = true;
        if (publicBaseUrl == null || publicBaseUrl.isBlank()) {
            publicBaseUrl = LanAddressUtil.normalizeBaseUrl("", fallbackHost, getListeningPort());
        }
        acceptThread = new Thread(this::acceptLoop, "HTTP-Accept-Thread");
        acceptThread.setDaemon(true);
        acceptThread.start();
        log("HTTP", "Web/QR ServerSocket đang lắng nghe tại " + publicBaseUrl);
    }

    public void stop() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
        }
    }

    public int getListeningPort() {
        return serverSocket == null ? requestedPort : serverSocket.getLocalPort();
    }

    public String getPublicBaseUrl() {
        return publicBaseUrl;
    }

    public void setPublicBaseUrl(String rawBaseUrl) {
        this.publicBaseUrl = LanAddressUtil.normalizeBaseUrl(rawBaseUrl, fallbackHost, getListeningPort());
        log("QR-DOMAIN", "Cập nhật địa chỉ gốc mã QR: " + this.publicBaseUrl);
        if (listener != null) {
            listener.onStateOrConnectionsChanged();
        }
    }

    public String buildTableQrUrl(String tableCode, String qrToken) {
        return publicBaseUrl + "/q/" + tableCode + "?k=" + qrToken;
    }

    public long getTotalHttpRequests() {
        return totalHttpRequests.get();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                Thread worker = new Thread(() -> handleConnection(client),
                        "HTTP-Worker-" + workerSeq.incrementAndGet());
                worker.setDaemon(true);
                worker.start();
            } catch (IOException e) {
                if (running) {
                    log("HTTP", "Lỗi accept HTTP: " + e.getMessage());
                }
            }
        }
    }

    private void handleConnection(Socket socket) {
        try (socket) {
            socket.setSoTimeout(10_000);
            socket.setTcpNoDelay(true);
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            BufferedOutputStream out = new BufferedOutputStream(socket.getOutputStream());

            HttpRequest req = readHttpRequest(in);
            if (req == null) {
                return;
            }
            totalHttpRequests.incrementAndGet();
            // Request qua reverse proxy / Cloudflare Tunnel cũng tới từ 127.0.0.1 nhưng thực chất là từ Internet,
            // nên chỉ tin "máy chủ tự truy cập" khi không có header chuyển tiếp.
            boolean viaProxy = req.headers.containsKey("cf-connecting-ip") || req.headers.containsKey("x-forwarded-for");
            boolean isLoopback = !viaProxy && socket.getInetAddress() != null && socket.getInetAddress().isLoopbackAddress();
            HttpResponse resp = routeRequest(req, isLoopback);
            writeHttpResponse(out, resp);
        } catch (Exception ignored) {
        }
    }

    private HttpResponse routeRequest(HttpRequest req, boolean isLoopback) {
        try {
            String path = req.path;
            String method = req.method;

            if ("GET".equals(method)) {
                if ("/".equals(path)) {
                    return HttpResponse.html(200, WebTemplates.landingPage(publicBaseUrl));
                }
                if (path.startsWith("/q/") || path.startsWith("/table/")) {
                    String prefix = path.startsWith("/q/") ? "/q/" : "/table/";
                    String code = path.substring(prefix.length()).trim();
                    String key = req.query.getOrDefault("k", "");
                    return HttpResponse.html(200, WebTemplates.customerOrderPage(code, key));
                }
                if ("/staff".equals(path) || "/staff/".equals(path)) {
                    return HttpResponse.html(200, WebTemplates.staffPosPage());
                }
                if ("/qr-sheet".equals(path)) {
                    String auth = req.query.getOrDefault("auth", req.headers.getOrDefault("x-auth-token", ""));
                    if (!isLoopback && store.findAuthenticatedUser(auth) == null) {
                        return HttpResponse.html(403,
                                "<!DOCTYPE html><meta charset='UTF-8'><body style='font-family:sans-serif;padding:32px;'>"
                                        + "<h3>Chỉ máy chủ tại quầy hoặc tài khoản nhân viên mới xem được bảng in mã QR.</h3>"
                                        + "<p><a href='/staff'>Đăng nhập nhân viên</a></p></body>");
                    }
                    var tables = store.getSnapshotInternal().getTables();
                    return HttpResponse.html(200, WebTemplates.printableQrSheetPage(tables, publicBaseUrl));
                }
                if ("/api/qr.svg".equals(path)) {
                    String text = req.query.getOrDefault("text", publicBaseUrl);
                    String svg = QrCodeGenerator.toSvg(text, 3);
                    return new HttpResponse(200, "image/svg+xml; charset=UTF-8", svg.getBytes(StandardCharsets.UTF_8));
                }
                if ("/api/vietqr.svg".equals(path)) {
                    long amount = parseLongSafe(req.query.getOrDefault("amount", "0"));
                    String info = req.query.getOrDefault("info", "CAFEFLOW");
                    var bank = store.getBankConfigInternal();
                    if (!bank.isUsable()) {
                        return HttpResponse.json(404, Map.of("ok", false, "errorCode", "VIETQR_DISABLED",
                                "message", "Quán chưa cấu hình tài khoản nhận chuyển khoản"));
                    }
                    String svg = QrCodeGenerator.toSvg(VietQrUtil.buildPayload(bank, amount, info), 3);
                    return new HttpResponse(200, "image/svg+xml; charset=UTF-8", svg.getBytes(StandardCharsets.UTF_8));
                }
                if ("/api/customer/state".equals(path)) {
                    String guestToken = req.headers.getOrDefault("x-guest-token", "");
                    var snap = store.getCustomerTableSnapshot(guestToken);
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("ok", true);
                    out.put("snapshot", WebJsonMapper.toCustomerSnapshotMap(store.getBankConfigInternal(), snap));
                    return HttpResponse.json(200, out);
                }
                if ("/api/staff/state".equals(path)) {
                    String authToken = req.headers.getOrDefault("x-auth-token", "");
                    UserAccount user = store.requireAuthenticated(authToken);
                    return HttpResponse.json(200, buildStaffResponseMap(authToken, user));
                }
            }

            if ("POST".equals(method)) {
                Map<String, Object> body = req.body.isBlank() ? Map.of() : SimpleJson.parseObject(req.body);
                return handlePostApi(path, req.headers, body);
            }

            return HttpResponse.json(404, Map.of("ok", false, "errorCode", "NOT_FOUND", "message", "Không tìm thấy đường dẫn"));
        } catch (StoreException ex) {
            int status = switch (ex.getErrorCode()) {
                case "UNAUTHORIZED" -> 401;
                case "FORBIDDEN", "INVALID_QR" -> 403;
                case "NOT_FOUND" -> 404;
                case "TABLE_QR_LOCKED", "CONFLICT" -> 409;
                default -> 400;
            };
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("ok", false);
            err.put("errorCode", ex.getErrorCode());
            err.put("message", ex.getMessage());
            return HttpResponse.json(status, err);
        } catch (Exception ex) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("ok", false);
            err.put("errorCode", "BAD_REQUEST");
            err.put("message", ex.getMessage() == null ? "Dữ liệu yêu cầu không hợp lệ" : ex.getMessage());
            return HttpResponse.json(400, err);
        }
    }

    @SuppressWarnings("unchecked")
    private HttpResponse handlePostApi(String path, Map<String, String> headers, Map<String, Object> body) {
        String guestToken = headers.getOrDefault("x-guest-token", "");
        String authToken = headers.getOrDefault("x-auth-token", "");
        String reqId = SimpleJson.getString(body, "requestId", UUID.randomUUID().toString());

        switch (path) {
            case "/api/customer/join" -> {
                String tableCode = SimpleJson.getString(body, "tableCode", "");
                String qrToken = SimpleJson.getString(body, "qrToken", "");
                String deviceId = SimpleJson.getString(body, "deviceId", headers.getOrDefault("x-device-id", ""));
                String deviceHint = SimpleJson.getString(body, "deviceHint", "Điện thoại Web");
                CustomerJoinResult res = store.joinTableViaQr(tableCode, qrToken, deviceId, deviceHint);
                log("QR-SCAN", "Khách mở QR " + res.table.getName() + " trên " + deviceHint);
                broadcast(PushEventType.TABLE_UPDATED, "Khách đang quét QR tại " + res.table.getName());
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("guestToken", res.guestToken);
                out.put("table", WebJsonMapper.toTableMap(res.table, false, null));
                out.put("snapshot", WebJsonMapper.toCustomerSnapshotMap(store.getBankConfigInternal(), res.customerSnapshot));
                return HttpResponse.json(200, out);
            }
            case "/api/customer/order" -> {
                String tableId = SimpleJson.getString(body, "tableId", "");
                List<Object> rawItems = (List<Object>) body.getOrDefault("items", List.of());
                List<OrderItemDraft> drafts = parseOrderDrafts(rawItems);
                var res = store.customerCreateOrder(guestToken, reqId, new CreateOrderRequest(tableId, drafts));
                log("QR-ORDER", res.message);
                if (!res.duplicate) {
                    broadcast(res.pushType, res.message);
                }
                var snap = store.getCustomerTableSnapshot(guestToken);
                return HttpResponse.json(200, Map.of(
                        "ok", true,
                        "duplicate", res.duplicate,
                        "message", res.message,
                        "snapshot", WebJsonMapper.toCustomerSnapshotMap(store.getBankConfigInternal(), snap)));
            }
            case "/api/customer/call-staff" -> {
                String reason = SimpleJson.getString(body, "reason", "Nhờ hỗ trợ tại bàn");
                var res = store.customerCallStaff(guestToken, reqId, reason);
                log("QR-CALL", res.message);
                if (!res.duplicate) {
                    broadcast(res.pushType, res.message);
                }
                var snap = store.getCustomerTableSnapshot(guestToken);
                return HttpResponse.json(200, Map.of(
                        "ok", true,
                        "message", res.message,
                        "snapshot", WebJsonMapper.toCustomerSnapshotMap(store.getBankConfigInternal(), snap)));
            }
            case "/api/customer/request-payment" -> {
                String methodHint = SimpleJson.getString(body, "methodHint", "");
                var res = store.customerRequestPayment(guestToken, reqId);
                if (!methodHint.isBlank()) {
                    store.customerCallStaff(guestToken, reqId + "-HINT", "Gọi thanh toán (" + methodHint + ")");
                }
                log("QR-PAY", res.message);
                if (!res.duplicate) {
                    broadcast(res.pushType, res.message);
                }
                var snap = store.getCustomerTableSnapshot(guestToken);
                return HttpResponse.json(200, Map.of(
                        "ok", true,
                        "message", res.message,
                        "snapshot", WebJsonMapper.toCustomerSnapshotMap(store.getBankConfigInternal(), snap)));
            }
            case "/api/staff/login" -> {
                String username = SimpleJson.getString(body, "username", "");
                String password = SimpleJson.getString(body, "password", "");
                LoginResult login = store.login(username, password);
                log("WEB-AUTH", login.user.getUsername() + " đăng nhập Web POS [" + login.user.getRolesLabel() + "]");
                Map<String, Object> out = buildStaffResponseMap(login.authToken, login.user);
                out.put("authToken", login.authToken);
                return HttpResponse.json(200, out);
            }
            case "/api/staff/logout" -> {
                store.logout(authToken);
                return HttpResponse.json(200, Map.of("ok", true));
            }
            case "/api/staff/open-table" -> {
                UserAccount user = store.requireAuthenticated(authToken);
                var res = store.openTable(authToken, reqId, SimpleJson.getString(body, "tableId", ""));
                if (!res.duplicate && res.pushType != null) broadcast(res.pushType, res.message);
                return HttpResponse.json(200, buildStaffResponseMap(authToken, user));
            }
            case "/api/staff/item-status" -> {
                UserAccount user = store.requireAuthenticated(authToken);
                OrderItemStatus st = OrderItemStatus.valueOf(SimpleJson.getString(body, "targetStatus", ""));
                var res = store.updateItemStatus(authToken, reqId, new UpdateItemStatusRequest(
                        SimpleJson.getString(body, "orderId", ""),
                        SimpleJson.getString(body, "orderItemId", ""),
                        st));
                if (!res.duplicate) broadcast(res.pushType, res.message);
                return HttpResponse.json(200, buildStaffResponseMap(authToken, user));
            }
            case "/api/staff/cancel-item" -> {
                UserAccount user = store.requireAuthenticated(authToken);
                var res = store.cancelOrderItem(authToken, reqId, new CancelItemRequest(
                        SimpleJson.getString(body, "orderId", ""),
                        SimpleJson.getString(body, "orderItemId", ""),
                        SimpleJson.getString(body, "reason", "")));
                if (!res.duplicate) broadcast(res.pushType, res.message);
                return HttpResponse.json(200, buildStaffResponseMap(authToken, user));
            }
            case "/api/staff/request-payment" -> {
                UserAccount user = store.requireAuthenticated(authToken);
                var res = store.requestPayment(authToken, reqId, SimpleJson.getString(body, "tableId", ""));
                if (!res.duplicate) broadcast(res.pushType, res.message);
                return HttpResponse.json(200, buildStaffResponseMap(authToken, user));
            }
            case "/api/staff/process-payment" -> {
                UserAccount user = store.requireAuthenticated(authToken);
                PaymentMethod pm = PaymentMethod.valueOf(SimpleJson.getString(body, "method", "CASH"));
                var res = store.processPayment(authToken, reqId, new ProcessPaymentRequest(
                        SimpleJson.getString(body, "sessionId", ""),
                        pm,
                        SimpleJson.getLong(body, "amountTendered", 0L),
                        SimpleJson.getBoolean(body, "closeTableImmediately", true),
                        SimpleJson.getString(body, "note", ""),
                        SimpleJson.getString(body, "voucherCode", ""),
                        SimpleJson.getLong(body, "manualDiscount", 0L)));
                log("WEB-PAY", res.message);
                if (!res.duplicate) broadcast(res.pushType, res.message);
                return HttpResponse.json(200, buildStaffResponseMap(authToken, user));
            }
            case "/api/staff/transfer-table" -> {
                UserAccount user = store.requireAuthenticated(authToken);
                var res = store.transferTable(authToken, reqId, new TransferTableRequest(
                        SimpleJson.getString(body, "fromTableId", ""),
                        SimpleJson.getString(body, "toTableId", "")));
                log("WEB-TABLE", res.message);
                if (!res.duplicate) broadcast(res.pushType, res.message);
                Map<String, Object> out = buildStaffResponseMap(authToken, user);
                out.put("message", res.message);
                return HttpResponse.json(200, out);
            }
            case "/api/staff/clean-table" -> {
                UserAccount user = store.requireAuthenticated(authToken);
                var res = store.markTableCleaned(authToken, reqId, SimpleJson.getString(body, "tableId", ""));
                if (!res.duplicate && res.pushType != null) broadcast(res.pushType, res.message);
                return HttpResponse.json(200, buildStaffResponseMap(authToken, user));
            }
            case "/api/staff/unlock-qr" -> {
                UserAccount user = store.requireAuthenticated(authToken);
                var res = store.unlockTableQr(
                        authToken,
                        reqId,
                        SimpleJson.getString(body, "tableId", ""),
                        SimpleJson.getBoolean(body, "rotateToken", false));
                log("QR-UNLOCK", res.message);
                if (!res.duplicate) broadcast(res.pushType, res.message);
                return HttpResponse.json(200, buildStaffResponseMap(authToken, user));
            }
            case "/api/staff/resolve-call" -> {
                UserAccount user = store.requireAuthenticated(authToken);
                var res = store.resolveServiceCall(authToken, reqId, SimpleJson.getString(body, "callId", ""));
                if (!res.duplicate) broadcast(res.pushType, res.message);
                return HttpResponse.json(200, buildStaffResponseMap(authToken, user));
            }
            case "/api/staff/toggle-menu" -> {
                UserAccount user = store.requireAuthenticated(authToken);
                var item = store.toggleMenuAvailability(
                        authToken,
                        SimpleJson.getString(body, "menuItemId", ""),
                        SimpleJson.getBoolean(body, "available", true));
                broadcast(PushEventType.MENU_UPDATED, "Cập nhật món: " + item.getName());
                return HttpResponse.json(200, buildStaffResponseMap(authToken, user));
            }
            default -> {
                return HttpResponse.json(404, Map.of("ok", false, "errorCode", "NOT_FOUND", "message", "API không tồn tại"));
            }
        }
    }

    private Map<String, Object> buildStaffResponseMap(String authToken, UserAccount user) {
        CafeStateSnapshot snap = store.getSnapshot(authToken);
        boolean manager = user.hasRole(Role.MANAGER);
        DashboardReport rep = manager
                ? store.getDashboardReport(authToken, LocalDate.now(), LocalDate.now())
                : null;
        DashboardReport week = manager
                ? store.getDashboardReport(authToken, LocalDate.now().minusDays(6), LocalDate.now())
                : null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("user", WebJsonMapper.toUserMap(user));
        out.put("snapshot", WebJsonMapper.toStaffSnapshotMap(snap, publicBaseUrl, rep, week));
        return out;
    }

    @SuppressWarnings("unchecked")
    private List<OrderItemDraft> parseOrderDrafts(List<Object> rawItems) {
        List<OrderItemDraft> drafts = new ArrayList<>();
        for (Object obj : rawItems) {
            Map<String, Object> m = (Map<String, Object>) obj;
            String menuItemId = SimpleJson.getString(m, "menuItemId", "");
            int qty = SimpleJson.getInt(m, "quantity", 1);
            String note = SimpleJson.getString(m, "note", "");
            List<SelectedOption> opts = new ArrayList<>();
            Object rawOpts = m.get("selectedOptions");
            if (rawOpts instanceof List<?> list) {
                for (Object ro : list) {
                    Map<String, Object> om = (Map<String, Object>) ro;
                    opts.add(new SelectedOption(
                            SimpleJson.getString(om, "groupName", ""),
                            SimpleJson.getString(om, "optionName", ""),
                            SimpleJson.getLong(om, "extraPrice", 0L)));
                }
            }
            drafts.add(new OrderItemDraft(menuItemId, qty, opts, note));
        }
        return drafts;
    }

    private static long parseLongSafe(String raw) {
        try {
            return Math.max(0L, Long.parseLong(raw.trim()));
        } catch (Exception e) {
            return 0L;
        }
    }

    private void broadcast(PushEventType type, String summary) {
        if (tcpServer != null && type != null) {
            tcpServer.broadcastStateUpdate(type, summary);
        }
    }

    private void log(String category, String msg) {
        if (listener != null) {
            listener.onNetworkLog(category, msg);
        }
    }

    private static HttpRequest readHttpRequest(InputStream in) throws IOException {
        ByteArrayOutputStream headerBuf = new ByteArrayOutputStream(512);
        int state = 0;
        while (headerBuf.size() < MAX_HEADER_BYTES) {
            int b = in.read();
            if (b == -1) {
                if (headerBuf.size() == 0) return null;
                break;
            }
            headerBuf.write(b);
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = (b == '\r') ? 1 : 0;
        }
        String rawHeaders = headerBuf.toString(StandardCharsets.UTF_8);
        String[] lines = rawHeaders.split("\r?\n");
        if (lines.length == 0 || lines[0].isBlank()) {
            return null;
        }

        String[] reqParts = lines[0].trim().split("\\s+");
        if (reqParts.length < 2) {
            return null;
        }
        String method = reqParts[0].toUpperCase(Locale.ROOT);
        String fullTarget = reqParts[1];
        String path = fullTarget;
        Map<String, String> query = new HashMap<>();
        int qIdx = fullTarget.indexOf('?');
        if (qIdx >= 0) {
            path = fullTarget.substring(0, qIdx);
            String qs = fullTarget.substring(qIdx + 1);
            for (String pair : qs.split("&")) {
                if (pair.isBlank()) continue;
                int eq = pair.indexOf('=');
                if (eq >= 0) {
                    query.put(
                            URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                            URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
                } else {
                    query.put(URLDecoder.decode(pair, StandardCharsets.UTF_8), "");
                }
            }
        }

        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(
                        line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                        line.substring(colon + 1).trim());
            }
        }

        int contentLen = 0;
        String cl = headers.get("content-length");
        if (cl != null && !cl.isBlank()) {
            contentLen = Math.min(MAX_BODY_BYTES, Math.max(0, Integer.parseInt(cl)));
        }
        String body = "";
        if (contentLen > 0) {
            byte[] bodyBytes = in.readNBytes(contentLen);
            body = new String(bodyBytes, StandardCharsets.UTF_8);
        }
        return new HttpRequest(method, path, query, headers, body);
    }

    private static void writeHttpResponse(BufferedOutputStream out, HttpResponse resp) throws IOException {
        String reason = switch (resp.status) {
            case 200 -> "OK";
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 409 -> "Conflict";
            default -> "Server Error";
        };
        String head = "HTTP/1.1 " + resp.status + " " + reason + "\r\n"
                + "Content-Type: " + resp.contentType + "\r\n"
                + "Content-Length: " + resp.body.length + "\r\n"
                + "Cache-Control: no-store, no-cache, must-revalidate\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(resp.body);
        out.flush();
    }

    private record HttpRequest(
            String method,
            String path,
            Map<String, String> query,
            Map<String, String> headers,
            String body) {
    }

    private record HttpResponse(int status, String contentType, byte[] body) {
        static HttpResponse html(int status, String html) {
            return new HttpResponse(status, "text/html; charset=UTF-8", html.getBytes(StandardCharsets.UTF_8));
        }

        static HttpResponse json(int status, Object data) {
            String json = SimpleJson.stringify(data);
            return new HttpResponse(status, "application/json; charset=UTF-8", json.getBytes(StandardCharsets.UTF_8));
        }
    }
}
