(() => {
    const status = document.getElementById('status');
    if (!status || !window.McLightingConnection) return;
    const token = window.McLightingConnectionToken;
    const send = (outcome, code = '') => window.McLightingConnection.postMessage(token + '|' + outcome + '|' + code);
    let observedStateRequest = false;
    const open = XMLHttpRequest.prototype.open;
    XMLHttpRequest.prototype.open = function (method, url) {
        const result = open.apply(this, arguments);
        if (method === 'GET' && (url === 'state.json' || url === '/state.json')) {
            observedStateRequest = true;
            this.addEventListener('loadend', () => {
                const code = this.status;
                if (!code) send('TRANSPORT');
                else if (code === 401 || code === 403) send('AUTH_REQUIRED', code);
                else if (code >= 500) send('DEVICE_ERROR', code);
                else if (code < 200 || code >= 300) send('HTTP_ERROR', code);
                else {
                    try {
                        const state = JSON.parse(this.responseText);
                        if (typeof validateState !== 'function') return;
                        validateState(state);
                        send('OK', code);
                    } catch (_) {
                        send('DEVICE_ERROR', code);
                    }
                }
            }, {once: true});
        }
        return result;
    };
    const report = () => {
        let outcome;
        const state = status.dataset.state;
        const text = status.textContent;
        if (!observedStateRequest && state === 'connected') outcome = 'OK';
        if (state === 'disconnected') {
            const translated = typeof lang === 'function' ? lang : key => key;
            if (text === translated('control_failed') || text === translated('logout_failed')) {
                outcome = 'COMMAND_FAILED';
            } else if (!observedStateRequest && (text === translated('request_failed') ||
                text === 'Unable to load device data. Reload the page.')) {
                outcome = 'TRANSPORT';
            }
        }
        if (outcome) send(outcome);
    };
    new MutationObserver(report).observe(status, {
        attributeFilter: ['data-state'], childList: true, characterData: true, subtree: true
    });
    report();
})();
