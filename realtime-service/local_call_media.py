"""The local call protocol accepts audio and, for video, anonymous lighting and framing categories."""


def call_media(opened):
    mode = opened.get('mode')
    keys = {'type', 'account_id', 'session_id', 'grant', 'mode'}
    if opened.get('type') != 'open' or mode not in ('PHONE', 'VIDEO'):
        raise ValueError('invalid local call')
    if mode == 'PHONE' and set(opened) == keys:
        return {'mode': mode}
    if (mode == 'VIDEO' and set(opened) in (keys | {'lighting'}, keys | {'lighting', 'framing'})
            and opened['lighting'] in ('DARK', 'BRIGHT', 'BACKLIT', 'EVEN')):
        media = {'mode': mode, 'lighting': opened['lighting']}
        if 'framing' not in opened:
            return media
        if opened['framing'] in ('UNASSESSED', 'FRAMED', 'TILTED', 'EDGE'):
            return dict(media, framing=opened['framing'])
    raise ValueError('invalid local media')
