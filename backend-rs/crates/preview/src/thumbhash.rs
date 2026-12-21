//! ThumbHash (<https://evanw.github.io/thumbhash/>), byte-for-byte the Go gateway's `thumbhash.go`, plus the
//! integer box filter of its `ImageThumbHash`.
//!
//! Bit-exactness rests on three details (contract 04 §3.10, G-P11): `round` is JavaScript's `floor(x + 0.5)`,
//! `cos` is Go's pure-Go `math.Cos` (ported below; libm may differ in the last ulp), and every `f64` expression is
//! evaluated in Go's order without fused multiply-add (Rust never contracts floating-point operations).

/// ThumbHash input bound: images are box-filtered to fit 100×100 first.
pub const MAX_THUMB_SIDE: usize = 100;

/// Why a ThumbHash could not be computed.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum ThumbHashError {
    /// The pixel grid is empty or larger than 100×100.
    #[error("thumbhash: {0}x{1} does not fit in 100x100")]
    Size(usize, usize),
    /// The RGBA buffer does not hold exactly `4*w*h` bytes.
    #[error("thumbhash: want {0} bytes of RGBA, got {1}")]
    Length(usize, usize),
}

// Go `math.Cos` constants, verbatim from src/math/sin.go: the literals carry more digits than an f64 holds, and
// keeping them as written makes the port checkable against the source.
#[allow(clippy::excessive_precision)]
const PI4A: f64 = 7.853_981_256_484_985_351_56e-1;
#[allow(clippy::excessive_precision)]
const PI4B: f64 = 3.774_894_707_930_798_176_68e-8;
#[allow(clippy::excessive_precision)]
const PI4C: f64 = 2.695_151_429_079_059_526_45e-15;
#[allow(clippy::excessive_precision)]
const SIN: [f64; 6] = [
    1.589_623_015_765_465_680_60e-10,
    -2.505_074_776_285_780_728_66e-8,
    2.755_731_362_138_572_452_13e-6,
    -1.984_126_982_958_953_859_96e-4,
    8.333_333_333_322_118_588_78e-3,
    -1.666_666_666_666_663_072_95e-1,
];
#[allow(clippy::excessive_precision)]
const COS: [f64; 6] = [
    -1.135_853_652_138_768_173_00e-11,
    2.087_570_084_197_473_167_78e-9,
    -2.755_731_417_929_673_881_12e-7,
    2.480_158_728_885_170_453_48e-5,
    -1.388_888_888_887_305_641_16e-3,
    4.166_666_666_666_659_292_18e-2,
];

/// Go's pure-Go `math.Cos` (src/math/sin.go) for arguments below 2^29, which is all ThumbHash ever passes.
pub(crate) fn go_cos(x: f64) -> f64 {
    if x.is_nan() || x.is_infinite() {
        return f64::NAN;
    }
    let mut sign = false;
    let x = x.abs();
    let mut j = (x * (4.0 / std::f64::consts::PI)) as u64;
    let mut y = j as f64;
    if j & 1 == 1 {
        j += 1;
        y += 1.0;
    }
    j &= 7;
    let z = ((x - y * PI4A) - y * PI4B) - y * PI4C;
    if j > 3 {
        j -= 4;
        sign = !sign;
    }
    if j > 1 {
        sign = !sign;
    }
    let zz = z * z;
    let y = if j == 1 || j == 2 {
        z + z * zz * ((((((SIN[0] * zz) + SIN[1]) * zz + SIN[2]) * zz + SIN[3]) * zz + SIN[4]) * zz + SIN[5])
    } else {
        1.0 - 0.5 * zz
            + zz * zz * ((((((COS[0] * zz) + COS[1]) * zz + COS[2]) * zz + COS[3]) * zz + COS[4]) * zz + COS[5])
    };
    if sign { -y } else { y }
}

/// JavaScript `Math.round`, as the reference encoder uses it.
fn round(x: f64) -> f64 {
    (x + 0.5).floor()
}

struct Encoded {
    dc: f64,
    ac: Vec<f64>,
    scale: f64,
}

fn encode_channel(channel: &[f64], w: usize, h: usize, nx: usize, ny: usize, fx: &mut [f64]) -> Encoded {
    let n = (w * h) as f64;
    let mut dc = 0.0;
    let mut ac = Vec::with_capacity(nx * ny);
    let mut scale: f64 = 0.0;
    for cy in 0..ny {
        let mut cx = 0;
        while cx * ny < nx * (ny - cy) {
            for (x, f) in fx.iter_mut().enumerate() {
                *f = go_cos(std::f64::consts::PI / w as f64 * cx as f64 * (x as f64 + 0.5));
            }
            let mut f = 0.0;
            for y in 0..h {
                let fy = go_cos(std::f64::consts::PI / h as f64 * cy as f64 * (y as f64 + 0.5));
                let row = &channel[y * w..(y + 1) * w];
                for (c, fxv) in row.iter().zip(fx.iter()) {
                    f += c * fxv * fy;
                }
            }
            f /= n;
            if cx > 0 || cy > 0 {
                ac.push(f);
                scale = scale.max(f.abs());
            } else {
                dc = f;
            }
            cx += 1;
        }
    }
    if scale > 0.0 {
        for v in &mut ac {
            *v = 0.5 + 0.5 / scale * *v;
        }
    }
    Encoded { dc, ac, scale }
}

/// Encodes `w*h` straight-alpha RGBA pixels (`1 ≤ w,h ≤ 100`) into a ThumbHash, like Go's `ThumbHash`.
pub fn thumb_hash(w: usize, h: usize, rgba: &[u8]) -> Result<Vec<u8>, ThumbHashError> {
    if w < 1 || h < 1 || w > MAX_THUMB_SIDE || h > MAX_THUMB_SIDE {
        return Err(ThumbHashError::Size(w, h));
    }
    if rgba.len() != w * h * 4 {
        return Err(ThumbHashError::Length(w * h * 4, rgba.len()));
    }
    let n = w * h;
    let (mut avg_r, mut avg_g, mut avg_b, mut avg_a) = (0.0f64, 0.0f64, 0.0f64, 0.0f64);
    for px in rgba.as_chunks::<4>().0 {
        let alpha = f64::from(px[3]) / 255.0;
        avg_r += alpha / 255.0 * f64::from(px[0]);
        avg_g += alpha / 255.0 * f64::from(px[1]);
        avg_b += alpha / 255.0 * f64::from(px[2]);
        avg_a += alpha;
    }
    if avg_a > 0.0 {
        avg_r /= avg_a;
        avg_g /= avg_a;
        avg_b /= avg_a;
    }
    let has_alpha = avg_a < n as f64;
    let l_limit = if has_alpha { 5.0 } else { 7.0 };
    let longest = w.max(h) as f64;
    let lx = (round(l_limit * w as f64 / longest) as i64).max(1) as usize;
    let ly = (round(l_limit * h as f64 / longest) as i64).max(1) as usize;
    let mut l = Vec::with_capacity(n);
    let mut p = Vec::with_capacity(n);
    let mut q = Vec::with_capacity(n);
    let mut a = Vec::with_capacity(if has_alpha { n } else { 0 });
    for px in rgba.as_chunks::<4>().0 {
        let alpha = f64::from(px[3]) / 255.0;
        let r = avg_r * (1.0 - alpha) + alpha / 255.0 * f64::from(px[0]);
        let g = avg_g * (1.0 - alpha) + alpha / 255.0 * f64::from(px[1]);
        let b = avg_b * (1.0 - alpha) + alpha / 255.0 * f64::from(px[2]);
        l.push((r + g + b) / 3.0);
        p.push((r + g) / 2.0 - b);
        q.push(r - g);
        if has_alpha {
            a.push(alpha);
        }
    }
    let mut fx = vec![0.0; w];
    let lc = encode_channel(&l, w, h, lx.max(3), ly.max(3), &mut fx);
    let pc = encode_channel(&p, w, h, 3, 3, &mut fx);
    let qc = encode_channel(&q, w, h, 3, 3, &mut fx);
    let ac = has_alpha.then(|| encode_channel(&a, w, h, 5, 5, &mut fx));
    let is_landscape = w > h;
    let header24 = round(63.0 * lc.dc) as i64
        | (round(31.5 + 31.5 * pc.dc) as i64) << 6
        | (round(31.5 + 31.5 * qc.dc) as i64) << 12
        | (round(31.0 * lc.scale) as i64) << 18
        | i64::from(has_alpha) << 23;
    let side = if is_landscape { ly } else { lx } as i64;
    let header16 = side
        | (round(63.0 * pc.scale) as i64) << 3
        | (round(63.0 * qc.scale) as i64) << 9
        | i64::from(is_landscape) << 15;
    let mut hash = Vec::with_capacity(32);
    hash.extend_from_slice(&[
        header24 as u8,
        (header24 >> 8) as u8,
        (header24 >> 16) as u8,
        header16 as u8,
        (header16 >> 8) as u8,
    ]);
    if let Some(ac) = &ac {
        hash.push((round(15.0 * ac.dc) as i64 | (round(15.0 * ac.scale) as i64) << 4) as u8);
    }
    let ac_start = hash.len();
    let mut index = 0usize;
    let channels = [Some(&lc), Some(&pc), Some(&qc), ac.as_ref()];
    for channel in channels.into_iter().flatten() {
        for f in &channel.ac {
            let pos = ac_start + (index >> 1);
            if hash.len() <= pos {
                hash.resize(pos + 1, 0);
            }
            hash[pos] |= ((round(15.0 * f) as i64) << ((index & 1) << 2)) as u8;
            index += 1;
        }
    }
    Ok(hash)
}

/// The thumbnail grid for a `width`×`height` image: `scale = min(1, 100/max(w,h))`, each side
/// `max(1, round_half_away(side*scale))`.
pub(crate) fn thumb_size(width: u32, height: u32) -> (u32, u32) {
    let scale = (MAX_THUMB_SIDE as f64 / f64::from(width.max(height))).min(1.0);
    let tw = ((f64::from(width) * scale).round() as u32).max(1);
    let th = ((f64::from(height) * scale).round() as u32).max(1);
    (tw, th)
}

/// The integer box filter of Go's `ImageThumbHash`, fed pixel by pixel in any order (so interlaced images need
/// no full frame). Pixels are Go `RGBA()` values: 16-bit, alpha-premultiplied.
///
/// Every source pixel falls into exactly one cell because the grid is never larger than the image; a cell's sum
/// is order-independent, so the result equals Go's row-major loop.
pub(crate) struct BoxFilter {
    height: u32,
    tw: u32,
    th: u32,
    /// Per cell: un-premultiplied R, G, B sums and the alpha sum.
    sums: Vec<[u64; 4]>,
    /// Column boundaries: cell `tx` covers `x_bounds[tx]..x_bounds[tx+1]`.
    x_bounds: Vec<u32>,
}

impl BoxFilter {
    /// A filter for a `width`×`height` image (both ≥ 1).
    pub(crate) fn new(width: u32, height: u32) -> BoxFilter {
        let (tw, th) = thumb_size(width, height);
        let x_bounds = (0..=tw).map(|tx| (u64::from(tx) * u64::from(width) / u64::from(tw)) as u32).collect();
        BoxFilter { height, tw, th, sums: vec![[0; 4]; (tw * th) as usize], x_bounds }
    }

    fn y_bound(&self, ty: u32) -> u32 {
        (u64::from(ty) * u64::from(self.height) / u64::from(self.th)) as u32
    }

    /// The cell row holding source row `y`.
    pub(crate) fn cell_row(&self, y: u32) -> u32 {
        let mut t = (u64::from(y) * u64::from(self.th) / u64::from(self.height)) as u32;
        while t + 1 < self.th && self.y_bound(t + 1) <= y {
            t += 1;
        }
        t
    }

    /// Feeds one source row (`row(x)` yields the premultiplied 16-bit RGBA of pixel `x`, for `x` in
    /// `0..width`).
    pub(crate) fn add_row(&mut self, y: u32, mut pixel: impl FnMut(u32) -> [u32; 4]) {
        let base = (self.cell_row(y) * self.tw) as usize;
        for tx in 0..self.tw as usize {
            let (x0, x1) = (self.x_bounds[tx], self.x_bounds[tx + 1]);
            let cell = &mut self.sums[base + tx];
            for x in x0..x1 {
                accumulate(cell, pixel(x));
            }
        }
    }

    /// Feeds one pixel at (`x`, `y`).
    pub(crate) fn add_pixel(&mut self, x: u32, y: u32, rgba: [u32; 4]) {
        let ty = self.cell_row(y);
        let tx = match self.x_bounds.binary_search(&x) {
            Ok(i) => i.min(self.tw as usize - 1),
            Err(i) => i - 1,
        };
        accumulate(&mut self.sums[(ty * self.tw) as usize + tx], rgba);
    }

    /// Averages every cell into straight 8-bit RGBA and encodes the ThumbHash.
    pub(crate) fn finish(self) -> Result<Vec<u8>, ThumbHashError> {
        let mut rgba = Vec::with_capacity((self.tw * self.th * 4) as usize);
        for ty in 0..self.th {
            let rows = u64::from(self.y_bound(ty + 1) - self.y_bound(ty)).max(1);
            for tx in 0..self.tw as usize {
                let cols = u64::from(self.x_bounds[tx + 1] - self.x_bounds[tx]).max(1);
                let count = rows * cols;
                let s = self.sums[(ty * self.tw) as usize + tx];
                rgba.extend_from_slice(&[
                    ((s[0] / count) >> 8) as u8,
                    ((s[1] / count) >> 8) as u8,
                    ((s[2] / count) >> 8) as u8,
                    ((s[3] / count) >> 8) as u8,
                ]);
            }
        }
        thumb_hash(self.tw as usize, self.th as usize, &rgba)
    }
}

/// Un-premultiplies a Go `RGBA()` value with integer division and adds it to a cell.
#[inline]
fn accumulate(cell: &mut [u64; 4], [r, g, b, a]: [u32; 4]) {
    if a == 0xffff {
        cell[0] += u64::from(r);
        cell[1] += u64::from(g);
        cell[2] += u64::from(b);
    } else if a > 0 {
        let a64 = u64::from(a);
        cell[0] += u64::from(r) * 0xffff / a64;
        cell[1] += u64::from(g) * 0xffff / a64;
        cell[2] += u64::from(b) * 0xffff / a64;
    }
    cell[3] += u64::from(a);
}

/// Go `color.NRGBA.RGBA()`.
#[inline]
pub(crate) fn nrgba(r: u8, g: u8, b: u8, a: u8) -> [u32; 4] {
    let a32 = u32::from(a);
    let ch = |c: u8| u32::from(c) * 0x101 * a32 / 0xff;
    [ch(r), ch(g), ch(b), a32 * 0x101]
}

/// Go `color.RGBA.RGBA()` for an opaque colour (`color.RGBA{r,g,b,0xff}`).
#[inline]
pub(crate) fn rgb(r: u8, g: u8, b: u8) -> [u32; 4] {
    [u32::from(r) * 0x101, u32::from(g) * 0x101, u32::from(b) * 0x101, 0xffff]
}

/// Go `color.NRGBA64.RGBA()`.
#[inline]
pub(crate) fn nrgba64(r: u16, g: u16, b: u16, a: u16) -> [u32; 4] {
    let a32 = u32::from(a);
    let ch = |c: u16| u32::from(c) * a32 / 0xffff;
    [ch(r), ch(g), ch(b), a32]
}

/// Go `color.YCbCr.RGBA()`.
#[inline]
pub(crate) fn ycbcr(y: u8, cb: u8, cr: u8) -> [u32; 4] {
    let yy1 = i32::from(y) * 0x10101;
    let cb1 = i32::from(cb) - 128;
    let cr1 = i32::from(cr) - 128;
    let clamp =
        |v: i32| -> u32 { if (v as u32) & 0xff00_0000 == 0 { (v >> 8) as u32 } else { (!(v >> 31) & 0xffff) as u32 } };
    [clamp(yy1 + 91881 * cr1), clamp(yy1 - 22554 * cb1 - 46802 * cr1), clamp(yy1 + 116_130 * cb1), 0xffff]
}

/// Go `color.CMYK.RGBA()`.
#[inline]
pub(crate) fn cmyk(c: u8, m: u8, y: u8, k: u8) -> [u32; 4] {
    let w = 0xffff - u32::from(k) * 0x101;
    let ch = |v: u8| (0xffff - u32::from(v) * 0x101) * w / 0xffff;
    [ch(c), ch(m), ch(y), 0xffff]
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hex(b: &[u8]) -> String {
        b.iter().map(|x| format!("{x:02x}")).collect()
    }

    fn image_hash(w: u32, h: u32, px: impl Fn(u32, u32) -> [u32; 4]) -> String {
        let mut f = BoxFilter::new(w, h);
        for y in 0..h {
            f.add_row(y, |x| px(x, y));
        }
        f.finish().map(|v| hex(&v)).unwrap_or_default()
    }

    #[test]
    fn golden_vectors_v_th_1_to_6() {
        let cases: [(usize, usize, Vec<u8>, &str); 6] = [
            (4, 4, [200, 30, 30, 255].repeat(16), "955a03070078543e8f78787788487858888ea333080f8802"),
            (4, 4, [200, 30, 30, 0, 10, 10, 10, 255].repeat(8), "0208820500586b208987840827000000000084708888887878"),
            (1, 1, vec![0, 0, 0, 255], "000802070000000000000000000000000000000000000000"),
            (1, 1, vec![255, 255, 255, 255], "3f087e070008f708888788708f7088f80888000000000000"),
            (1, 1, vec![0, 0, 0, 0], "00088205000000000000000000000000000000000000000000"),
            (
                3,
                2,
                vec![255, 0, 0, 255, 0, 255, 0, 255, 0, 0, 255, 255, 255, 255, 0, 128, 0, 255, 255, 64, 255, 0, 255, 0],
                "d9d88593a4997b785088776fa6b79f8a78787b87884808",
            ),
        ];
        for (w, h, rgba, want) in cases {
            assert_eq!(thumb_hash(w, h, &rgba).map(|v| hex(&v)).as_deref(), Ok(want), "{w}x{h}");
        }
    }

    #[test]
    fn golden_vectors_v_th_7_to_10() {
        // V-TH-7: the test page's 320×160 gradient, color.RGBA{x, y, 128, 255}.
        assert_eq!(image_hash(320, 160, |x, y| rgb(x as u8, y as u8, 128)), "da360a2c94045b97818778887777047148e077");
        // V-TH-8: 400×100 all-zero RGBA (fully transparent black).
        assert_eq!(image_hash(400, 100, |_, _| [0; 4]), "0008820180000000000000000000000000000000000000");
        // V-TH-9: 250×173 NRGBA gradient with alpha.
        assert_eq!(
            image_hash(250, 173, |x, y| nrgba(
                (x * 7) as u8,
                (255 - y) as u8,
                ((x + y) * 3) as u8,
                (55 + (x * 200) / 249) as u8
            )),
            "a3a8851b8a2977775f7878776f77078970878888788878"
        );
        // V-TH-10: 30×60 RGBA gradient.
        assert_eq!(
            image_hash(30, 60, |x, y| rgb((x * 8) as u8, (y * 4) as u8, (200 - y * 3) as u8)),
            "1cf8097c18706788788887787887757008f788"
        );
    }

    #[test]
    fn shape_checks() {
        let h = thumb_hash(4, 4, &[200, 30, 30, 255].repeat(16)).unwrap_or_default();
        assert_eq!((h.len(), h[2] >> 7), (24, 0));
        let ha = thumb_hash(4, 4, &[200, 30, 30, 0, 10, 10, 10, 255].repeat(8)).unwrap_or_default();
        assert_eq!(ha[2] >> 7, 1);
        assert_eq!(thumb_hash(101, 1, &[0; 404]), Err(ThumbHashError::Size(101, 1)));
        assert_eq!(thumb_hash(2, 2, &[0; 15]), Err(ThumbHashError::Length(16, 15)));
        let wide = image_hash(400, 100, |_, _| [0; 4]);
        assert_eq!(u8::from_str_radix(&wide[8..10], 16).unwrap_or(0) >> 7, 1);
    }

    #[test]
    fn pixel_order_does_not_matter() {
        let px = |x: u32, y: u32| nrgba((x * 3) as u8, (y * 5) as u8, 77, (x + y) as u8);
        let mut rows = BoxFilter::new(37, 23);
        let mut pixels = BoxFilter::new(37, 23);
        for y in 0..23 {
            rows.add_row(y, |x| px(x, y));
        }
        for y in (0..23).rev() {
            for x in (0..37).rev() {
                pixels.add_pixel(x, y, px(x, y));
            }
        }
        assert_eq!(rows.finish(), pixels.finish());
        assert_eq!(thumb_size(1000, 1), (100, 1));
        assert_eq!(thumb_size(250, 173), (100, 69));
    }

    #[test]
    fn go_cos_matches_reference_points() {
        assert_eq!(go_cos(0.0), 1.0);
        assert!((go_cos(std::f64::consts::PI) + 1.0).abs() < 1e-15);
        assert!((go_cos(1.0) - 0.540_302_305_868_139_8).abs() < 1e-15);
        assert!(go_cos(f64::NAN).is_nan());
        assert_eq!(ycbcr(255, 128, 128), [0xffff, 0xffff, 0xffff, 0xffff]);
        assert_eq!(ycbcr(0, 128, 128), [0, 0, 0, 0xffff]);
        assert_eq!(cmyk(0, 0, 0, 0), [0xffff, 0xffff, 0xffff, 0xffff]);
        assert_eq!(nrgba64(0xffff, 0, 0, 0x8000), [0x8000, 0, 0, 0x8000]);
    }
}
