"""Deterministic geometric media fixtures. Contains no images of people or identities."""
from dataclasses import dataclass

WIDTH, HEIGHT, FPS, FRAMES = 224, 144, 10, 44
FRAME_BYTES = WIDTH * HEIGHT * 3
ROWS = ('fixture.person-shape', 'fixture.face-shape')
BODY, FACE, EYE = (26, 210, 221), (209, 39, 211), (248, 222, 68)
LEFT, TOP = 0, 1


def _box(frame, x, y, w, h, color):
    segment = bytes(color) * w
    for yy in range(y, y+h):
        start = (WIDTH * yy + x) * 3
        frame[start:start+len(segment)] = segment


def render(detector, index):
    if detector not in ROWS or not 0 <= index < FRAMES:
        raise ValueError('unsupported synthetic scene')
    frame = bytearray(bytes((28, 35, 56)) * (WIDTH * HEIGHT))
    for x in range(0, WIDTH, 32):
        _box(frame,x,8,2,116,(44,57,67))
    _box(frame,0,125,WIDTH,19,(49,58,73))
    _box(frame,0,124,WIDTH,1,(65,78,91))
    # Frames 7..11 contain deliberately similar same-color negatives.
    if 7 <= index < 12:
        if detector == ROWS[0]:
            _box(frame,40,30,20,79,BODY)  # No shoulder/leg profile.
        else:
            _box(frame,50,38,59,62,FACE)
            _box(frame,64,54,8,7,EYE)  # Missing second eye.
            _box(frame,72,80,12,4,EYE)
    if 14 <= index < 34 or 36 <= index < 41:
        x = 34 + (index - 14) * 5 if index < 34 else 143 + (index - 36) * 4
        if detector == ROWS[0]:
            _box(frame,x+14,24,16,17,BODY)   # Square mannequin head.
            _box(frame,x+8,43,27,34,BODY)    # Shoulders and torso.
            _box(frame,x+3,47,5,22,BODY)
            _box(frame,x+35,47,5,22,BODY)
            _box(frame,x+9,77,9,33,BODY)     # Separated feet.
            _box(frame,x+25,77,9,33,BODY)
        else:
            _box(frame,x+3,41,54,54,FACE)    # Geometric avatar, not a face photo.
            _box(frame,x+7,36,46,62,FACE)
            _box(frame,x+14,54,8,7,EYE)
            _box(frame,x+37,54,8,7,EYE)
            _box(frame,x+24,79,13,4,EYE)
    return bytes(frame)


def _segments(xs):
    if not xs:
        return []
    out = [[xs[0], xs[0]]]
    for val in xs[1:]:
        if val > out[-1][-1]+1:
            out.append([val,val])
        else:
            out[-1][-1] = val
    return out


def detect(frame, detector):
    if len(frame) != FRAME_BYTES or detector not in ROWS:
        raise ValueError('invalid fixture detector input')
    is_body = detector == ROWS[0]
    rows = [[] for _ in range(HEIGHT)]
    eyes = [[] for _ in range(HEIGHT)]
    for i, (r,g,b) in enumerate(zip(frame[::3], frame[1::3], frame[2::3])):
        y,x = divmod(i,WIDTH)
        if (r<90 and g>120 and b>120) if is_body else (r>140 and g<110 and b>140):
            rows[y].append(x)
        elif not is_body and r>200 and g>155 and b<140:
            eyes[y].append(x)
    ys = [y for y,row in enumerate(rows) if len(row) >= 5]
    if not ys:
        return None
    top,bottom = ys[0],ys[-1]
    left = min(min(rows[y]) for y in ys)
    right = max(max(rows[y]) for y in ys)
    w,h = right-left+1,bottom-top+1
    if is_body:
        if not (31 <= w <= 47 and 75 <= h <= 96):
            return None
        shoulders = len(rows[top+h//3])
        feet = _segments(rows[top+4*h//5])
        if shoulders < 30 or len(feet) != 2 or any(b-a+1 < 6 for a,b in feet):
            return None
    else:
        if not (47 <= w <= 62 and 51 <= h <= 68):
            return None
        # Scan a narrow row band: YUV420 resampling can move the chroma threshold by one row.
        def row(y):
            return [x for x in eyes[y] if left < x < right]
        def eye_pair(y):
            seg = _segments(row(y))
            return len(seg) == 2 and all(5 <= b-a+1 <= 12 for a,b in seg)
        eye_y, mouth_y = top+h//3, top+7*h//10
        if not any(eye_pair(y) for y in range(eye_y-2,eye_y+3)):
            return None
        if not any(8 <= len(row(y)) <= 18 for y in range(mouth_y-2,mouth_y+3)):
            return None
    return left,top,w,h


@dataclass
class LocalTrack:
    """One-frame continuity within one scene/run, no transfers, identities or embeddings."""
    previous: tuple | None = None
    number: int = 0

    def observe(self, box):
        if box is None:
            self.previous = None
            return None
        if self.previous is None or abs(self.previous[LEFT]-box[LEFT]) > 12 or abs(self.previous[TOP]-box[TOP]) > 8:
            self.number += 1
        self.previous = box
        return f'local-{self.number}'
