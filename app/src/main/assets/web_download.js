(function (token, limit) {
    if (window !== window.top) return;
    const bridge = window.McLightingDownload;
    const click = HTMLAnchorElement.prototype.click;
    let reading = false;
    function send(fields) {
        bridge.postMessage(JSON.stringify(Object.assign({token}, fields)));
    }
    function handle(link) {
        if (!link.hasAttribute('download')) return false;
        const url = link.href;
        const name = link.download.slice(0, 512);
        if (link.protocol === 'http:' || link.protocol === 'https:') {
            if (link.origin === location.origin && url.length <= 8192) send({url, name});
            return true;
        }
        if (link.protocol !== 'blob:' && link.protocol !== 'data:') return true;
        if (reading || (link.protocol === 'blob:' && link.origin !== location.origin)) return true;
        if (link.protocol === 'data:' && url.length > limit * 3 + 1024) {
            send({error: true});
            return true;
        }
        reading = true;
        // Start fetching before the caller can revoke the object URL.
        fetch(url).then(async response => {
            const reader = response.body.getReader();
            const chunks = [];
            let size = 0;
            try {
                for (;;) {
                    const {done, value} = await reader.read();
                    if (done) break;
                    size += value.byteLength;
                    if (size > limit) throw new Error('size');
                    chunks.push(value);
                }
            } finally {
                await reader.cancel();
            }
            const mime = response.headers.get('Content-Type') || '';
            await new Promise((resolve, reject) => {
                const file = new FileReader();
                file.onerror = reject;
                file.onload = () => {
                    send({name, mime: mime.slice(0, 256), bytes: file.result.split(',')[1]});
                    resolve();
                };
                file.readAsDataURL(new Blob(chunks, {type: 'application/octet-stream'}));
            });
        }).catch(() => send({error: true})).finally(() => { reading = false; });
        return true;
    }
    HTMLAnchorElement.prototype.click = function () {
        if (!handle(this)) return click.call(this);
    };
    document.addEventListener('click', event => {
        if (event.defaultPrevented || event.button !== 0) return;
        const link = event.target.closest && event.target.closest('a[href][download]');
        if (link && handle(link)) event.preventDefault();
    });
})
