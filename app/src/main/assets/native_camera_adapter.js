(token => {
    'use strict';
    const bridge = window.McLightingCamera;
    if (!bridge || !document.documentElement.classList.contains('app-mode')) return;

    const panel = () => document.querySelector('#ledMapView:not([hidden]) [data-camera][open]');
    const control = (section, role) => section?.querySelector('[data-camera-role="' + role + '"]');
    let adapter, starting, streaming, replaying;
    const send = (...fields) => bridge.postMessage([token, ...fields].join('|'));
    let nextZoomId = 0, queuedZoom, zoomTimer, lastZoomSent = -Infinity;
    const zoomRequests = new Map();
    const zoomError = status => Object.assign(new Error('Camera zoom: ' + status), {code: status});
    function cancelZoom() {
        clearTimeout(zoomTimer);
        zoomTimer = undefined;
        queuedZoom?.reject(zoomError('inactive'));
        queuedZoom = undefined;
        for (const request of zoomRequests.values()) {
            clearTimeout(request.timeout);
            request.reject(zoomError('inactive'));
        }
        zoomRequests.clear();
    }
    function sendZoom(request, action, ...args) {
        const id = String(++nextZoomId);
        request.timeout = setTimeout(() => {
            zoomRequests.delete(id);
            request.reject(zoomError('timeout'));
            flushZoom();
        }, 6000);
        zoomRequests.set(id, request);
        send(action, id, ...args);
    }
    function flushZoom() {
        if (!queuedZoom || zoomTimer || [...zoomRequests.values()].some(request => request.setting)) return;
        const remaining = 150 - (performance.now() - lastZoomSent);
        if (remaining > 0) {
            zoomTimer = setTimeout(() => { zoomTimer = undefined; flushZoom(); }, remaining);
            return;
        }
        const request = queuedZoom;
        queuedZoom = undefined;
        lastZoomSent = performance.now();
        sendZoom(request, 'setZoom', request.ratio);
    }
    const list = () => send('list', document.documentElement.lang === 'ru' ? 'ru' : 'en');
    const stop = () => {
        cancelZoom();
        if (starting || streaming) send('stop');
        starting = streaming = undefined;
    };
    const source = value => {
        adapter = value?.state === 'ready' ? value : undefined;
        if (adapter) {
            adapter.getZoom = () => new Promise((resolve, reject) => {
                if (!panel() || document.hidden) { reject(zoomError('inactive')); return; }
                sendZoom({resolve, reject}, 'getZoom');
            });
            adapter.setZoomRatio = ratio => new Promise((resolve, reject) => {
                if (!streaming || document.hidden) { reject(zoomError('inactive')); return; }
                if (typeof ratio !== 'number' || !Number.isFinite(ratio) || ratio <= 0) {
                    reject(zoomError('invalid'));
                    return;
                }
                queuedZoom?.reject(zoomError('superseded'));
                queuedZoom = {resolve, reject, ratio, setting: true};
                flushZoom();
            });
            adapter.configure = selection => {
                cancelZoom();
                starting = streaming = undefined;
                const key = 'cameraId' in selection ? 'cameraId' : 'resolutionId';
                send('configure', key, selection[key]);
            };
        }
        window.dispatchEvent(new CustomEvent('mclighting-camera-source', {detail:value}));
    };

    function start(section) {
        const button = control(section, 'connect');
        if (!adapter || starting || streaming || !button || button.disabled || control(section, 'url')?.disabled) return;
        starting = button;
        const status = control(section, 'status');
        if (status && typeof lang === 'function') status.textContent = lang('camera_connecting');
        send('start');
    }

    function hideCapture(section) {
        control(section, 'capture')?.style.setProperty('display', 'none', 'important');
    }

    window.addEventListener('mclighting-camera-request', () => {
        const section = panel();
        if (section && !document.hidden) {
            hideCapture(section);
            list();
        }
    });
    bridge.onmessage = ({data}) => {
        const message = JSON.parse(data);
        if (message.event === 'zoom') {
            const request = zoomRequests.get(message.id);
            if (!request) return;
            clearTimeout(request.timeout);
            zoomRequests.delete(message.id);
            if (adapter) adapter.zoom = message.zoom;
            const detail = {...message.zoom, streamId: message.streamId};
            if (message.status === 'ok') request.resolve(detail);
            else request.reject(zoomError(message.status));
            if (message.status !== 'failed') flushZoom();
            return;
        }
        const button = starting;
        if (message.event === 'stopped') {
            cancelZoom();
            starting = streaming = undefined;
        }
        const section = panel();
        if (!section || document.hidden) { stop(); return; }
        if (message.event === 'started' && (!button || control(section, 'connect') !== button)) {
            send('stop');
            return;
        }
        source(message.source);
        if (message.event === 'started') {
            starting = undefined;
            streaming = section;
            replaying = true;
            try { button.click(); } finally { replaying = false; }
        } else if (message.event === 'source') {
            hideCapture(section);
            start(section);
        }
    };
    document.addEventListener('click', event => {
        if (replaying || !adapter || !event.isTrusted || document.hidden) return;
        const section = panel();
        const button = control(section, 'connect');
        if (!button || !button.contains(event.target)) return;
        if (control(section, 'url')?.disabled) {
            stop();
            return;
        }
        event.stopImmediatePropagation();
        if (starting) {
            stop();
            source(adapter);
            return;
        }
        start(section);
    }, true);
    new MutationObserver(() => {
        const section = panel();
        if ((starting && control(section, 'connect') !== starting) ||
            (streaming && (section !== streaming || !control(section, 'url')?.disabled))) stop();
        if (!section) {
            adapter = undefined;
            return;
        }
        if (streaming === section && !document.hidden) {
            const resume = control(section, 'resume');
            if (resume && !resume.hidden && !resume.disabled) resume.click();
        }
    }).observe(document.body, {
        subtree:true, childList:true, attributes:true, attributeFilter:['open','hidden','disabled']
    });
    document.addEventListener('visibilitychange', () => {
        if (document.hidden) stop();
        else if (panel()) list();
    });
    window.addEventListener('offline', () => {
        stop();
        if (panel() && adapter) source(adapter);
    });
    window.addEventListener('pagehide', stop);
    const initialPanel = panel();
    if (initialPanel && !document.hidden) {
        hideCapture(initialPanel);
        list();
    }
})
