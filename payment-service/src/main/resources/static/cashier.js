(function () {
    "use strict";

    const state = {
        token: null,
        storeId: null,
        terminalId: null,
        orderNo: null,
        order: null,
        payment: null,
        renderedQr: null,
        orderSignature: null,
        traceSignature: null,
        itemQty: {},
        refundFailureKind: {},
        pollTimer: null,
        busy: false,
    };

    const notice = document.getElementById("notice");
    const sessionForm = document.getElementById("session-form");
    const orderForm = document.getElementById("order-form");
    const orderLines = document.getElementById("order-lines");
    const addLineBtn = document.getElementById("add-line-btn");
    const storeInput = document.getElementById("store-id");
    const terminalInput = document.getElementById("terminal-id");
    const paymentPanel = document.getElementById("payment-panel");
    const callbackPanel = document.getElementById("callback-panel");
    const callbackResult = document.getElementById("callback-result");
    const refundPanel = document.getElementById("refund-panel");
    const tracePanel = document.getElementById("trace-panel");
    const qrBox = document.querySelector(".qr-box");
    const qrContainer = document.getElementById("qr");
    const DEMO_SKUS = ["SKU-1", "SKU-2", "SKU-3"];
    const MAX_ORDER_LINES = 100;

    function clearNotice() {
        notice.hidden = true;
        notice.textContent = "";
    }

    function showError(error) {
        const message = error && error.message ? error.message : String(error);
        notice.textContent = error && error.demoHint
            ? "Start the app with the demo profile to use the cashier page. " + message
            : message;
        notice.hidden = false;
    }

    async function api(path, options) {
        const opts = options || {};
        const headers = { Accept: "application/json" };
        if (opts.body !== undefined) {
            headers["Content-Type"] = "application/json";
        }
        if (state.token && opts.auth !== false) {
            headers.Authorization = "Bearer " + state.token;
        }
        const response = await fetch(path, {
            method: opts.method || "GET",
            headers: headers,
            body: opts.body === undefined ? undefined : JSON.stringify(opts.body),
        });
        const text = await response.text();
        let body = null;
        if (text) {
            try {
                body = JSON.parse(text);
            } catch (ignored) {
                body = null;
            }
        }
        if (!response.ok) {
            const error = new Error((body && body.message) || "HTTP " + response.status);
            error.status = response.status;
            error.code = body && body.code;
            throw error;
        }
        return body;
    }

    function formatMoney(money) {
        if (!money || typeof money.amountMinor !== "number") {
            return "—";
        }
        const negative = money.amountMinor < 0;
        const absolute = Math.abs(money.amountMinor);
        const major = Math.floor(absolute / 100);
        const minor = String(absolute % 100).padStart(2, "0");
        const symbol = money.currency === "CNY" ? "¥" : (money.currency || "") + " ";
        return (negative ? "-" : "") + symbol + major + "." + minor;
    }

    function formatInstant(value) {
        if (!value) {
            return "—";
        }
        const parsed = new Date(value);
        if (Number.isNaN(parsed.getTime())) {
            return String(value);
        }
        return parsed.toLocaleString();
    }

    function setBusy(busy) {
        state.busy = busy;
        if (busy) {
            document.querySelectorAll("button").forEach(function (button) {
                button.disabled = true;
            });
            return;
        }
        refreshStaticControls();
        if (state.order) {
            renderOrder();
        }
    }

    async function runAction(action) {
        if (state.busy) {
            return;
        }
        clearNotice();
        setBusy(true);
        try {
            await action();
        } catch (error) {
            showError(error);
        } finally {
            setBusy(false);
        }
    }

    function refreshOrderLineControls() {
        const rows = Array.from(orderLines.querySelectorAll(".order-line"));
        rows.forEach(function (row) {
            const remove = row.querySelector(".line-remove");
            if (remove) {
                remove.disabled = state.busy || rows.length <= 1;
            }
        });
        addLineBtn.disabled = state.busy || !state.token || rows.length >= MAX_ORDER_LINES;
    }

    function nextFreeDemoSku() {
        const used = new Set(
            Array.from(orderLines.querySelectorAll(".line-sku")).map(function (input) {
                return input.value.trim();
            })
        );
        return DEMO_SKUS.find(function (sku) {
            return !used.has(sku);
        }) || "SKU-1";
    }

    function addOrderLine(sku, qty) {
        const row = document.createElement("div");
        row.className = "order-line";

        const skuLabel = document.createElement("label");
        skuLabel.textContent = "SKU";
        const skuField = document.createElement("input");
        skuField.className = "line-sku";
        skuField.setAttribute("list", "demo-skus");
        skuField.maxLength = 64;
        skuField.required = true;
        skuField.value = sku;
        skuLabel.appendChild(skuField);

        const qtyLabel = document.createElement("label");
        qtyLabel.textContent = "Quantity";
        const qtyField = document.createElement("input");
        qtyField.className = "line-qty";
        qtyField.type = "number";
        qtyField.min = "1";
        qtyField.max = "999";
        qtyField.required = true;
        qtyField.value = String(qty);
        qtyLabel.appendChild(qtyField);

        const remove = document.createElement("button");
        remove.type = "button";
        remove.className = "secondary small line-remove";
        remove.textContent = "Remove";
        remove.addEventListener("click", function () {
            if (orderLines.querySelectorAll(".order-line").length <= 1) {
                return;
            }
            row.remove();
            refreshOrderLineControls();
        });

        row.appendChild(skuLabel);
        row.appendChild(qtyLabel);
        row.appendChild(remove);
        orderLines.appendChild(row);
        refreshOrderLineControls();
    }

    function refreshCallbackControls() {
        const disabled = state.busy || !state.orderNo;
        [
            "cb-pay-success",
            "cb-pay-failed",
            "cb-pay-mismatch",
            "cb-pay-wrong-tx",
            "cb-pay-wrong-merchant",
            "cb-refund-unknown",
        ].forEach(function (id) {
            const button = document.getElementById(id);
            if (button) {
                button.disabled = disabled;
            }
        });
    }

    function showCallbackResult(result) {
        if (!result) {
            callbackResult.hidden = true;
            callbackResult.textContent = "";
            return;
        }
        callbackResult.textContent =
            "outcome=" + result.outcome +
            ", resultingStatus=" + result.resultingStatus +
            ", duplicate=" + result.duplicate +
            ", callbackId=" + result.callbackId;
        callbackResult.hidden = false;
    }

    function refreshStaticControls() {
        const status = state.order ? state.order.status : null;
        const paying = status === "PAYING";
        document.getElementById("session-btn").disabled = state.busy || !!state.token;
        storeInput.disabled = !!state.token;
        terminalInput.disabled = !!state.token;
        document.getElementById("charge-btn").disabled = state.busy || !state.token;
        document.getElementById("cancel-btn").disabled = state.busy || !paying;
        document.getElementById("pay-success-btn").disabled = state.busy || !state.orderNo;
        document.getElementById("pay-failed-btn").disabled = state.busy || !state.orderNo;
        refreshCallbackControls();
        refreshOrderLineControls();
    }

    function statusClass(status) {
        if (status === "PAID" || status === "PARTIAL_REFUNDED" || status === "FULL_REFUNDED") {
            return "badge paid";
        }
        if (
            status === "PAY_FAILED" ||
            status === "CLOSED" ||
            status === "EXPIRED" ||
            status === "FORCE_CLOSED" ||
            status === "REFUND_MANUAL_REQUIRED" ||
            status === "ABNORMAL_REFUNDING"
        ) {
            return "badge bad";
        }
        return "badge waiting";
    }

    function renderQr(text) {
        if (!text) {
            qrContainer.innerHTML = "";
            state.renderedQr = null;
            return;
        }
        if (state.renderedQr === text) {
            return;
        }
        const code = qrcode(0, "M");
        code.addData(text);
        code.make();
        qrContainer.innerHTML = code.createSvgTag({ cellSize: 5, margin: 10, scalable: true });
        state.renderedQr = text;
    }

    function renderOrder() {
        if (!state.orderNo) {
            paymentPanel.hidden = true;
            callbackPanel.hidden = true;
            refundPanel.hidden = true;
            tracePanel.hidden = true;
            callbackResult.hidden = true;
            refreshStaticControls();
            return;
        }
        paymentPanel.hidden = false;
        callbackPanel.hidden = false;
        tracePanel.hidden = false;
        const order = state.order;
        if (!order) {
            refreshStaticControls();
            return;
        }

        const badge = document.getElementById("status-badge");
        badge.textContent = order.status;
        badge.className = statusClass(order.status);

        document.getElementById("order-no").textContent = order.orderNo || state.orderNo;
        document.getElementById("order-amount").textContent = formatMoney(order.amount);
        document.getElementById("paid-amount").textContent = formatMoney(order.paidAmount);
        document.getElementById("order-channel").textContent = order.channel || "—";

        const paying = order.status === "PAYING";
        const payment = state.payment;
        const showQr = paying && payment && payment.qrCode;
        qrBox.hidden = !showQr;
        document.getElementById("qr-text").textContent = showQr ? payment.qrCode : "—";
        renderQr(showQr ? payment.qrCode : null);

        const showRefund =
            order.status !== "PAYING" || (order.refunds && order.refunds.length > 0);
        refundPanel.hidden = !showRefund;
        if (showRefund) {
            renderItems(order);
            renderRefunds(order);
        }
        refreshStaticControls();
        updateCountdown();
    }

    function tableCell(text, className) {
        const cell = document.createElement("td");
        cell.textContent = text;
        if (className) {
            cell.className = className;
        }
        return cell;
    }

    function renderItems(order) {
        const body = document.getElementById("items-body");
        body.innerHTML = "";
        const items = order.items || [];
        if (items.length === 0) {
            appendEmptyRow(body, 5, "No items.");
            return;
        }
        const canRefund = order.status === "PAID" || order.status === "PARTIAL_REFUNDED";
        items.forEach(function (item) {
            const row = document.createElement("tr");
            row.appendChild(tableCell(item.sku, "mono"));
            row.appendChild(tableCell(String(item.qty)));
            row.appendChild(tableCell(String(item.refundableQty)));
            row.appendChild(tableCell(formatMoney(item.refundableAmount)));
            const action = document.createElement("td");
            if (canRefund && item.refundableQty > 0) {
                const input = document.createElement("input");
                input.type = "number";
                input.min = "1";
                input.max = String(item.refundableQty);
                input.value = state.itemQty[item.itemId] || "1";
                input.style.width = "64px";
                input.disabled = state.busy;
                input.addEventListener("input", function () {
                    state.itemQty[item.itemId] = input.value;
                });
                input.addEventListener("change", function () {
                    state.itemQty[item.itemId] = input.value;
                });
                const button = document.createElement("button");
                button.type = "button";
                button.className = "small";
                button.textContent = "Refund";
                button.disabled = state.busy;
                button.addEventListener("click", function () {
                    const qty = Number(input.value);
                    if (!Number.isInteger(qty) || qty < 1 || qty > item.refundableQty) {
                        showError(new Error("Refund quantity must be between 1 and " + item.refundableQty));
                        return;
                    }
                    runAction(function () {
                        return initiateRefund(item.itemId, qty);
                    });
                });
                action.appendChild(input);
                action.appendChild(document.createTextNode(" "));
                action.appendChild(button);
            } else {
                action.textContent = "—";
            }
            row.appendChild(action);
            body.appendChild(row);
        });
    }

    function renderRefunds(order) {
        const body = document.getElementById("refunds-body");
        body.innerHTML = "";
        const refunds = order.refunds || [];
        if (refunds.length === 0) {
            appendEmptyRow(body, 4, "No refunds.");
            return;
        }
        refunds.forEach(function (refund) {
            const row = document.createElement("tr");
            row.appendChild(tableCell(refund.refundId, "mono"));
            row.appendChild(tableCell(refund.status));
            row.appendChild(tableCell(formatMoney(refund.amount)));
            const actions = document.createElement("td");
            const select = document.createElement("select");
            select.disabled = state.busy;
            [["NON_RETRYABLE", "Non-retryable"], ["RETRYABLE", "Retryable"]].forEach(function (option) {
                const element = document.createElement("option");
                element.value = option[0];
                element.textContent = option[1];
                select.appendChild(element);
            });
            select.value = state.refundFailureKind[refund.refundId] || "NON_RETRYABLE";
            select.addEventListener("change", function () {
                state.refundFailureKind[refund.refundId] = select.value;
            });
            const successButton = document.createElement("button");
            successButton.type = "button";
            successButton.className = "small";
            successButton.textContent = "Demo: refund success";
            successButton.disabled = state.busy;
            successButton.addEventListener("click", function () {
                runAction(function () {
                    return simulateRefund(refund.refundId, true, null);
                });
            });
            const failureButton = document.createElement("button");
            failureButton.type = "button";
            failureButton.className = "small danger";
            failureButton.textContent = "Demo: refund failed";
            failureButton.disabled = state.busy;
            failureButton.addEventListener("click", function () {
                runAction(function () {
                    return simulateRefund(refund.refundId, false, select.value);
                });
            });
            actions.appendChild(select);
            actions.appendChild(document.createTextNode(" "));
            actions.appendChild(successButton);
            actions.appendChild(document.createTextNode(" "));
            actions.appendChild(failureButton);
            row.appendChild(actions);
            body.appendChild(row);
        });
    }

    function appendEmptyRow(body, colspan, text) {
        const row = document.createElement("tr");
        const cell = document.createElement("td");
        cell.colSpan = colspan;
        cell.textContent = text;
        cell.className = "muted";
        row.appendChild(cell);
        body.appendChild(row);
    }

    function renderTrace(trace) {
        const gatewayRows = (trace.gatewayOutbox || []).map(function (row) {
            return [String(row.id), row.taskType, row.status, String(row.retryCount), row.payload || ""];
        });
        renderTraceRows("gateway-outbox-body", 5, gatewayRows);

        const auditOutboxRows = (trace.auditOutbox || []).map(function (row) {
            return [row.eventType, row.status, String(row.retryCount), row.payload || ""];
        });
        renderTraceRows("audit-outbox-body", 4, auditOutboxRows);

        const auditLogRows = (trace.auditLog || []).map(function (row) {
            return [
                row.event,
                (row.fromState || "—") + " → " + (row.toState || "—"),
                row.outcome,
                row.actor || "—",
            ];
        });
        renderTraceRows("audit-log-body", 4, auditLogRows);

        const callbackRows = (trace.callbacks || []).map(function (row) {
            return [row.callbackId, row.eventType, row.processingOutcome || "—", formatInstant(row.receivedAt)];
        });
        renderTraceRows("callbacks-body", 4, callbackRows);
    }

    function renderTraceRows(bodyId, colspan, rows) {
        const body = document.getElementById(bodyId);
        body.innerHTML = "";
        if (rows.length === 0) {
            appendEmptyRow(body, colspan, "No rows yet.");
            return;
        }
        rows.forEach(function (values) {
            const row = document.createElement("tr");
            values.forEach(function (value) {
                row.appendChild(tableCell(value === null || value === undefined ? "" : String(value), "mono"));
            });
            body.appendChild(row);
        });
    }

    function updateCountdown() {
        const target = document.getElementById("countdown");
        if (!state.order || state.order.status !== "PAYING" || !state.payment || !state.payment.expiresAt) {
            target.textContent = "—";
            return;
        }
        const remaining = new Date(state.payment.expiresAt).getTime() - Date.now();
        if (remaining <= 0) {
            target.textContent = "00:00";
            return;
        }
        const totalSeconds = Math.floor(remaining / 1000);
        const minutes = String(Math.floor(totalSeconds / 60)).padStart(2, "0");
        const seconds = String(totalSeconds % 60).padStart(2, "0");
        target.textContent = minutes + ":" + seconds;
    }

    async function startSession() {
        try {
            const body = await api("/api/v1/demo/cashier/session", {
                method: "POST",
                auth: false,
                body: {
                    storeId: storeInput.value.trim(),
                    terminalId: terminalInput.value.trim(),
                },
            });
            state.token = body.token;
            state.storeId = body.storeId;
            state.terminalId = body.terminalId;
            document.getElementById("session-status").textContent =
                "Connected: " + state.storeId + " / " + state.terminalId;
            document.getElementById("order-panel").hidden = false;
            refreshStaticControls();
        } catch (error) {
            if (error.status === 401 || error.status === 404) {
                error.demoHint = true;
            }
            throw error;
        }
    }

    async function createOrder() {
        const now = Date.now();
        const random = Math.floor(Math.random() * 10000);
        const orderNo = "POS-" + now + "-" + random;
        const basketId = "basket-" + now + "-" + random;
        const rows = Array.from(orderLines.querySelectorAll(".order-line"));
        if (rows.length === 0) {
            throw new Error("Add at least one product.");
        }
        if (rows.length > MAX_ORDER_LINES) {
            throw new Error("An order may contain at most " + MAX_ORDER_LINES + " product lines.");
        }
        const items = rows.map(function (row) {
            const sku = row.querySelector(".line-sku").value.trim();
            const qty = Number(row.querySelector(".line-qty").value);
            if (!sku) {
                throw new Error("SKU is required on every product line.");
            }
            if (!Number.isInteger(qty) || qty < 1 || qty > 999) {
                throw new Error("Quantity must be an integer between 1 and 999.");
            }
            return { sku: sku, qty: qty };
        });
        const body = await api("/api/v1/pos/orders", {
            method: "POST",
            body: {
                orderNo: orderNo,
                storeId: state.storeId,
                terminalId: state.terminalId,
                basketId: basketId,
                currency: "CNY",
                items: items,
            },
        });
        state.orderNo = body.orderNo;
        state.payment = body.payment || null;
        state.order = null;
        state.orderSignature = null;
        state.traceSignature = null;
        state.itemQty = {};
        state.refundFailureKind = {};
        state.renderedQr = null;
        showCallbackResult(null);
        await refreshOrder();
        await refreshTrace();
        startPolling();
    }

    async function refreshOrder() {
        if (!state.orderNo) {
            return;
        }
        const order = await api("/api/v1/orders/" + encodeURIComponent(state.orderNo));
        const signature = JSON.stringify(order);
        if (signature === state.orderSignature) {
            return;
        }
        state.order = order;
        state.orderSignature = signature;
        renderOrder();
    }

    async function refreshTrace() {
        if (!state.orderNo) {
            return;
        }
        const trace = await api("/api/v1/demo/cashier/orders/" + encodeURIComponent(state.orderNo) + "/trace");
        const signature = JSON.stringify(trace);
        if (signature === state.traceSignature) {
            return;
        }
        state.traceSignature = signature;
        renderTrace(trace);
    }

    async function cancelOrder() {
        await api("/api/v1/pos/orders/" + encodeURIComponent(state.orderNo) + "/cancel", {
            method: "POST",
            body: { reason: "CUSTOMER_CHANGED_MIND" },
        });
        await refreshOrder();
        await refreshTrace();
    }

    async function simulatePayment(success) {
        const suffix = success ? "/pay-success" : "/pay-failed";
        const result = await api(
            "/api/v1/demo/cashier/orders/" + encodeURIComponent(state.orderNo) + suffix,
            { method: "POST" }
        );
        showCallbackResult(result);
        await refreshOrder();
        await refreshTrace();
    }

    function mismatchAmountMinor() {
        const amount = state.order && state.order.amount ? state.order.amount.amountMinor : 1;
        return amount > 1 ? amount - 1 : amount + 1;
    }

    function wrongChannelTxId() {
        const tx = state.order && state.order.channelTxId ? state.order.channelTxId : "demo-tx";
        return tx + "-WRONG";
    }

    async function triggerCallback(spec) {
        const result = await api(
            "/api/v1/demo/cashier/orders/" + encodeURIComponent(state.orderNo) + "/callbacks",
            { method: "POST", body: spec }
        );
        showCallbackResult(result);
        await refreshOrder();
        await refreshTrace();
    }

    async function initiateRefund(itemId, qty) {
        await api(
            "/api/v1/pos/orders/" + encodeURIComponent(state.orderNo) + "/items/" + encodeURIComponent(itemId) + "/refunds",
            {
                method: "POST",
                body: { qty: qty, reason: "DEMO_REFUND", force: false },
            }
        );
        await refreshOrder();
        await refreshTrace();
    }

    async function simulateRefund(refundId, success, failureKind) {
        const suffix = success ? "/refund-success" : "/refund-failed";
        const body = success ? { refundId: refundId } : { refundId: refundId, failureKind: failureKind };
        const result = await api(
            "/api/v1/demo/cashier/orders/" + encodeURIComponent(state.orderNo) + suffix,
            { method: "POST", body: body }
        );
        showCallbackResult(result);
        await refreshOrder();
        await refreshTrace();
    }

    function startPolling() {
        stopPolling();
        state.pollTimer = setInterval(async function () {
            if (!state.orderNo || state.busy) {
                return;
            }
            try {
                await refreshOrder();
                await refreshTrace();
            } catch (error) {
                showError(error);
            }
        }, 1000);
    }

    function stopPolling() {
        if (state.pollTimer) {
            clearInterval(state.pollTimer);
            state.pollTimer = null;
        }
    }

    sessionForm.addEventListener("submit", function (event) {
        event.preventDefault();
        runAction(startSession);
    });

    orderForm.addEventListener("submit", function (event) {
        event.preventDefault();
        runAction(createOrder);
    });

    addLineBtn.addEventListener("click", function () {
        if (state.busy) {
            return;
        }
        addOrderLine(nextFreeDemoSku(), "1");
    });

    document.getElementById("cancel-btn").addEventListener("click", function () {
        runAction(cancelOrder);
    });

    document.getElementById("pay-success-btn").addEventListener("click", function () {
        runAction(function () {
            return simulatePayment(true);
        });
    });

    document.getElementById("pay-failed-btn").addEventListener("click", function () {
        runAction(function () {
            return simulatePayment(false);
        });
    });

    document.getElementById("cb-pay-success").addEventListener("click", function () {
        runAction(function () {
            return simulatePayment(true);
        });
    });

    document.getElementById("cb-pay-failed").addEventListener("click", function () {
        runAction(function () {
            return simulatePayment(false);
        });
    });

    document.getElementById("cb-pay-mismatch").addEventListener("click", function () {
        runAction(function () {
            return triggerCallback({
                type: "PAY_SUCCESS",
                amountMinor: mismatchAmountMinor(),
            });
        });
    });

    document.getElementById("cb-pay-wrong-tx").addEventListener("click", function () {
        runAction(function () {
            return triggerCallback({
                type: "PAY_SUCCESS",
                channelTxId: wrongChannelTxId(),
            });
        });
    });

    document.getElementById("cb-pay-wrong-merchant").addEventListener("click", function () {
        runAction(function () {
            return triggerCallback({
                type: "PAY_SUCCESS",
                merchantId: "M-WRONG",
            });
        });
    });

    document.getElementById("cb-refund-unknown").addEventListener("click", function () {
        runAction(function () {
            return triggerCallback({
                type: "REFUND_CALLBACK_SUCCESS",
                refundId: "RF-UNKNOWN-" + Date.now(),
            });
        });
    });

    addOrderLine("SKU-1", "1");
    refreshStaticControls();
    setInterval(updateCountdown, 250);
})();
