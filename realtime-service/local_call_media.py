"""The local call protocol accepts audio and, for video, one lighting category."""


def call_media(opened):
    mode = opened.get('mode')
    keys = {'type', 'account_id', 'session_id', 'grant', 'mode'}
    if opened.get('type') != 'open' or mode not in ('PHONE', 'VIDEO'):
        raise ValueError('invalid local call')
    if mode == 'PHONE' and set(opened) == keys:
        return {'mode': mode}
    if (mode == 'VIDEO' and set(opened) == keys | {'lighting'}
            and opened['lighting'] in ('DARK', 'BRIGHT', 'BACKLIT', 'EVEN')):
        return {'mode': mode, 'lighting': opened['lighting']}
    raise ValueError('invalid local media')
