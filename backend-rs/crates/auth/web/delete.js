'use strict';

(function () {
  const startForm = document.getElementById('start-form');
  const confirmForm = document.getElementById('confirm-form');
  const status = document.getElementById('status');
  let sessionId = null;

  function show(message, isError) {
    status.textContent = message;
    status.className = isError ? 'error' : '';
  }

  async function post(path, body) {
    const response = await fetch(path, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
      credentials: 'omit',
      cache: 'no-store',
    });
    let code = null;
    if (!response.ok) {
      try {
        code = (await response.json()).code;
      } catch (ignored) {
        code = null;
      }
    }
    return { status: response.status, code: code, response: response };
  }

  function explain(result) {
    switch (result.code) {
      case 'invalid':
        return 'Enter the number in international format, starting with + and the country code.';
      case 'bad_code':
        return 'That code is wrong or has expired. Check it, or request a new one.';
      case 'rate_limited':
        return 'Too many attempts. Wait a minute and try again.';
      case 'registration_locked':
        return 'This account is protected by a Two-Step Verification PIN. Delete it in the app: ' +
          'Settings › Security › Delete account.';
      case 'otp_unavailable':
        return 'Codes cannot be sent right now. Delete the account in the app, or try again later.';
      default:
        return 'Something went wrong. Try again later.';
    }
  }

  startForm.addEventListener('submit', async function (event) {
    event.preventDefault();
    const phone = document.getElementById('phone').value.trim();
    show('Sending code…', false);
    try {
      const result = await post('/v1/account/delete/web/start', { phone: phone });
      if (result.status !== 200) {
        show(explain(result), true);
        return;
      }
      sessionId = (await result.response.json()).session_id;
      confirmForm.hidden = false;
      document.getElementById('code').focus();
      show('If this number can receive messages, a code is on its way.', false);
    } catch (e) {
      show('No connection. Check your network and try again.', true);
    }
  });

  confirmForm.addEventListener('submit', async function (event) {
    event.preventDefault();
    const code = document.getElementById('code').value.trim();
    if (!document.getElementById('understand').checked) {
      show('Tick the box to confirm that you understand deletion is permanent.', true);
      return;
    }
    if (!/^[0-9]{6}$/.test(code)) {
      show('Enter the six-digit code.', true);
      return;
    }
    show('Deleting…', false);
    try {
      const result = await post('/v1/account/delete/web/confirm', { session_id: sessionId, code: code });
      if (result.status !== 204) {
        show(explain(result), true);
        return;
      }
      startForm.hidden = true;
      confirmForm.hidden = true;
      show('Done. If an account was registered with this number, it has been deleted with all its data.', false);
    } catch (e) {
      show('No connection. Check your network and try again.', true);
    }
  });
}());
