(function (expectedUrl) {
    if (location.href !== expectedUrl) return null;

    const dialogs = document.querySelectorAll('dialog[open]');
    const dialog = dialogs[dialogs.length - 1];
    if (dialog) {
        const cancel = dialog.querySelector('[data-action="leave-cancel"]');
        if (cancel && !cancel.disabled) cancel.click();
        else if (typeof dialog.requestClose === 'function') dialog.requestClose();
        else if (dialog.dispatchEvent(new Event('cancel', {cancelable: true}))) dialog.close();
        return true;
    }

    const scanner = document.querySelector('[data-camera][open]:not([hidden])');
    if (scanner && scanner.getClientRects().length) {
        // The WEB handler awaits IDENTIFY cleanup and restores the existing editor.
        scanner.querySelector('[data-camera-role="back"]')?.click();
        return true;
    }

    const fullscreen = document.querySelector('#ledMapView.map-expanded:not([hidden]) [data-action="full"]');
    if (fullscreen) {
        fullscreen.click();
        return true;
    }
    return false;
})
