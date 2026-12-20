//! `decodeThumb`: GIF, JPEG and PNG (the only formats the Go gateway registers, chosen by magic bytes) decoded
//! straight into the ThumbHash box filter, so an image costs one row of pixels rather than a whole frame.
//!
//! PNG and GIF reproduce Go's `RGBA()` value for every pixel type (contract §3.10), so their hashes match the Go
//! gateway byte for byte. JPEG goes through zune-jpeg, whose IDCT and chroma upsampling differ from Go's by ±1 in
//! a few samples; the contract only asks for a close blur placeholder there.

use crate::thumbhash::{BoxFilter, cmyk, nrgba, nrgba64, rgb, ycbcr};
use std::io::Cursor;

/// Maps one decoded pixel to Go's 16-bit premultiplied `RGBA()`.
type PixelFn = fn(&[u8]) -> [u32; 4];

/// `maxImagePixels`.
pub(crate) const MAX_IMAGE_PIXELS: u64 = 40_000_000;

/// A decoded thumbnail: the ThumbHash and the decoded image's width and height.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct Thumb {
    pub hash: Vec<u8>,
    pub width: u32,
    pub height: u32,
}

/// Why no thumbnail was produced (never surfaced to clients: the preview simply has none).
#[derive(Debug, PartialEq, Eq)]
pub(crate) enum DecodeError {
    UnknownFormat,
    TooLarge,
    Malformed,
}

/// Go `decodeThumb`: sniff, check `DecodeConfig` against the pixel cap, decode, hash.
pub(crate) fn decode_thumb(data: &[u8]) -> Result<Thumb, DecodeError> {
    if data.starts_with(b"\x89PNG\r\n\x1a\n") {
        png_thumb(data)
    } else if data.len() >= 6 && data.starts_with(b"GIF8") && (data[4] == b'7' || data[4] == b'9') && data[5] == b'a' {
        gif_thumb(data)
    } else if data.starts_with(b"\xff\xd8") {
        jpeg_thumb(data)
    } else {
        Err(DecodeError::UnknownFormat)
    }
}

fn check_pixels(width: u64, height: u64) -> Result<(), DecodeError> {
    if width == 0 || height == 0 {
        return Err(DecodeError::Malformed);
    }
    if width * height > MAX_IMAGE_PIXELS {
        return Err(DecodeError::TooLarge);
    }
    Ok(())
}

fn finish(filter: BoxFilter, width: u32, height: u32) -> Result<Thumb, DecodeError> {
    let hash = filter.finish().map_err(|_| DecodeError::Malformed)?;
    Ok(Thumb { hash, width, height })
}

// ---- PNG ----

/// Adam7 passes: (x0, dx, y0, dy).
const ADAM7: [(u32, u32, u32, u32); 7] =
    [(0, 8, 0, 8), (4, 8, 0, 8), (0, 4, 4, 8), (2, 4, 0, 4), (0, 2, 2, 4), (1, 2, 0, 2), (0, 1, 1, 2)];

/// The (x0, dx, y) placement of every row the PNG decoder yields, in order.
fn row_schedule(width: u32, height: u32, interlaced: bool) -> Vec<(u32, u32, u32)> {
    if !interlaced {
        return (0..height).map(|y| (0, 1, y)).collect();
    }
    let mut rows = Vec::new();
    for (x0, dx, y0, dy) in ADAM7 {
        // Passes with no pixels in either direction are skipped by the decoder.
        if width <= x0 || height <= y0 {
            continue;
        }
        let mut y = y0;
        while y < height {
            rows.push((x0, dx, y));
            y += dy;
        }
    }
    rows
}

fn png_thumb(data: &[u8]) -> Result<Thumb, DecodeError> {
    let mut decoder = png::Decoder::new_with_limits(Cursor::new(data), png::Limits { bytes: 64 << 20 });
    // EXPAND: palette → RGB(A) (tRNS entries as alpha), gray < 8 bit scaled by bit replication, tRNS → alpha.
    // That is exactly the set of Go colour models listed in contract §3.10.
    decoder.set_transformations(png::Transformations::EXPAND);
    let mut reader = decoder.read_info().map_err(|_| DecodeError::Malformed)?;
    let (width, height, interlaced) = {
        let info = reader.info();
        (info.width, info.height, info.interlaced)
    };
    check_pixels(u64::from(width), u64::from(height))?;
    let (color, depth) = reader.output_color_type();
    let channels = color.samples();
    let bytes_per_sample = if depth == png::BitDepth::Sixteen { 2 } else { 1 };
    let bpp = channels * bytes_per_sample;
    let pixel: PixelFn = match (color, bytes_per_sample) {
        (png::ColorType::Rgb, 1) => |p| rgb(p[0], p[1], p[2]),
        (png::ColorType::Rgba, 1) => |p| nrgba(p[0], p[1], p[2], p[3]),
        (png::ColorType::Grayscale, 1) => |p| rgb(p[0], p[0], p[0]),
        (png::ColorType::GrayscaleAlpha, 1) => |p| nrgba(p[0], p[0], p[0], p[1]),
        (png::ColorType::Rgb, 2) => |p| [be16(p, 0), be16(p, 2), be16(p, 4), 0xffff],
        (png::ColorType::Rgba, 2) => |p| nrgba64(be16u(p, 0), be16u(p, 2), be16u(p, 4), be16u(p, 6)),
        (png::ColorType::Grayscale, 2) => |p| [be16(p, 0), be16(p, 0), be16(p, 0), 0xffff],
        (png::ColorType::GrayscaleAlpha, 2) => |p| nrgba64(be16u(p, 0), be16u(p, 0), be16u(p, 0), be16u(p, 2)),
        _ => return Err(DecodeError::Malformed),
    };
    let mut filter = BoxFilter::new(width, height);
    for (x0, dx, y) in row_schedule(width, height, interlaced) {
        let row = match reader.next_row() {
            Ok(Some(r)) => r,
            _ => return Err(DecodeError::Malformed),
        };
        let pixels = row.data().chunks_exact(bpp);
        let expected = (width - x0).div_ceil(dx) as usize;
        if pixels.len() < expected {
            return Err(DecodeError::Malformed);
        }
        for (i, p) in pixels.take(expected).enumerate() {
            filter.add_pixel(x0 + dx * i as u32, y, pixel(p));
        }
    }
    finish(filter, width, height)
}

#[inline]
fn be16(p: &[u8], i: usize) -> u32 {
    u32::from(u16::from_be_bytes([p[i], p[i + 1]]))
}

#[inline]
fn be16u(p: &[u8], i: usize) -> u16 {
    u16::from_be_bytes([p[i], p[i + 1]])
}

// ---- GIF ----

/// GIF interlace passes: (first row, step).
const GIF_PASSES: [(u32, u32); 4] = [(0, 8), (4, 8), (2, 4), (1, 2)];

fn gif_thumb(data: &[u8]) -> Result<Thumb, DecodeError> {
    let mut options = gif::DecodeOptions::new();
    options.set_color_output(gif::ColorOutput::Indexed);
    options.set_memory_limit(gif::MemoryLimit::Bytes(std::num::NonZeroU64::MIN.saturating_add(64 << 20)));
    options.check_frame_consistency(true);
    let mut decoder = options.read_info(Cursor::new(data)).map_err(|_| DecodeError::Malformed)?;
    let frame = match decoder.next_frame_info() {
        Ok(Some(f)) => f,
        _ => return Err(DecodeError::Malformed),
    };
    let (width, height) = (u32::from(frame.width), u32::from(frame.height));
    let (interlaced, transparent) = (frame.interlaced, frame.transparent);
    let palette: Vec<u8> = match &frame.palette {
        Some(p) => p.clone(),
        None => decoder.global_palette().map(<[u8]>::to_vec).ok_or(DecodeError::Malformed)?,
    };
    check_pixels(u64::from(width), u64::from(height))?;
    let colors = palette.len() / 3;
    let order: Vec<u32> = if interlaced {
        GIF_PASSES.iter().flat_map(|&(start, step)| (start..height).step_by(step as usize)).collect()
    } else {
        (0..height).collect()
    };
    // The filter works on the frame's own rectangle: Go reports and hashes `Bounds()` of the first frame.
    let mut filter = BoxFilter::new(width, height);
    let mut row = vec![0u8; width as usize];
    for y in order {
        if !decoder.fill_buffer(&mut row).map_err(|_| DecodeError::Malformed)? {
            // "gif: not enough image data".
            return Err(DecodeError::Malformed);
        }
        filter.add_row(y, |x| {
            let idx = row[x as usize];
            if Some(idx) == transparent {
                return [0, 0, 0, 0];
            }
            let i = usize::from(idx);
            match palette.get(i * 3..i * 3 + 3) {
                Some(c) => rgb(c[0], c[1], c[2]),
                None => [0, 0, 0, 0xffff],
            }
        });
        // Go rejects indices past a palette of fewer than 256 colours.
        if colors < 256 && row.iter().any(|&i| usize::from(i) >= colors && Some(i) != transparent) {
            return Err(DecodeError::Malformed);
        }
    }
    finish(filter, width, height)
}

// ---- JPEG ----

fn jpeg_thumb(data: &[u8]) -> Result<Thumb, DecodeError> {
    use zune_jpeg::zune_core::colorspace::ColorSpace;
    use zune_jpeg::zune_core::options::DecoderOptions;

    let options = DecoderOptions::default().set_max_width(1 << 16).set_max_height(1 << 16).set_strict_mode(false);
    let mut header = zune_jpeg::JpegDecoder::new_with_options(Cursor::new(data), options);
    header.decode_headers().map_err(|_| DecodeError::Malformed)?;
    let info = header.info().ok_or(DecodeError::Malformed)?;
    let (width, height) = (u32::from(info.width), u32::from(info.height));
    check_pixels(u64::from(width), u64::from(height))?;
    // Ask for the colour model Go decodes into and apply Go's own `RGBA()` conversion to it.
    let (out, channels, pixel): (ColorSpace, usize, PixelFn) = match header.input_colorspace() {
        Some(ColorSpace::Luma) => (ColorSpace::Luma, 1, |p| rgb(p[0], p[0], p[0])),
        Some(ColorSpace::CMYK | ColorSpace::YCCK) => (ColorSpace::CMYK, 4, |p| cmyk(p[0], p[1], p[2], p[3])),
        _ => (ColorSpace::YCbCr, 3, |p| ycbcr(p[0], p[1], p[2])),
    };
    let mut decoder = zune_jpeg::JpegDecoder::new_with_options(Cursor::new(data), options.jpeg_set_out_colorspace(out));
    let pixels = decoder.decode().map_err(|_| DecodeError::Malformed)?;
    if decoder.output_colorspace() != Some(out) {
        return Err(DecodeError::Malformed);
    }
    let stride = width as usize * channels;
    if pixels.len() < stride * height as usize {
        return Err(DecodeError::Malformed);
    }
    let mut filter = BoxFilter::new(width, height);
    for (y, line) in pixels.chunks_exact(stride).take(height as usize).enumerate() {
        filter.add_row(y as u32, |x| pixel(&line[x as usize * channels..(x as usize + 1) * channels]));
    }
    drop(pixels);
    finish(filter, width, height)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn png_rgba(width: u32, height: u32, interlaced: bool, pixel: impl Fn(u32, u32) -> [u8; 4]) -> Vec<u8> {
        if interlaced {
            return adam7_png_rgba(width, height, pixel);
        }
        let mut out = Vec::new();
        {
            let mut enc = png::Encoder::new(&mut out, width, height);
            enc.set_color(png::ColorType::Rgba);
            enc.set_depth(png::BitDepth::Eight);
            let mut w = enc.write_header().unwrap();
            let mut data = Vec::with_capacity((width * height * 4) as usize);
            for y in 0..height {
                for x in 0..width {
                    data.extend_from_slice(&pixel(x, y));
                }
            }
            w.write_image_data(&data).unwrap();
        }
        out
    }

    /// An Adam7-interlaced RGBA8 PNG assembled by hand (the png encoder writes progressive images only).
    fn adam7_png_rgba(width: u32, height: u32, pixel: impl Fn(u32, u32) -> [u8; 4]) -> Vec<u8> {
        use std::io::Write as _;
        fn chunk(out: &mut Vec<u8>, kind: &[u8; 4], data: &[u8]) {
            out.extend_from_slice(&(data.len() as u32).to_be_bytes());
            let mut crc = flate2::Crc::new();
            crc.update(kind);
            crc.update(data);
            out.extend_from_slice(kind);
            out.extend_from_slice(data);
            out.extend_from_slice(&crc.sum().to_be_bytes());
        }
        let mut raw = Vec::new();
        for (x0, dx, y0, dy) in ADAM7 {
            if width <= x0 || height <= y0 {
                continue;
            }
            for y in (y0..height).step_by(dy as usize) {
                raw.push(0); // filter: none
                for x in (x0..width).step_by(dx as usize) {
                    raw.extend_from_slice(&pixel(x, y));
                }
            }
        }
        let mut z = flate2::write::ZlibEncoder::new(Vec::new(), flate2::Compression::fast());
        z.write_all(&raw).unwrap();
        let idat = z.finish().unwrap();
        let mut ihdr = Vec::new();
        ihdr.extend_from_slice(&width.to_be_bytes());
        ihdr.extend_from_slice(&height.to_be_bytes());
        ihdr.extend_from_slice(&[8, 6, 0, 0, 1]); // 8-bit RGBA, deflate, adaptive filters, Adam7
        let mut out = b"\x89PNG\r\n\x1a\n".to_vec();
        chunk(&mut out, b"IHDR", &ihdr);
        chunk(&mut out, b"IDAT", &idat);
        chunk(&mut out, b"IEND", &[]);
        out
    }

    fn png_rgb(width: u32, height: u32, pixel: impl Fn(u32, u32) -> [u8; 3]) -> Vec<u8> {
        let mut out = Vec::new();
        {
            let mut enc = png::Encoder::new(&mut out, width, height);
            enc.set_color(png::ColorType::Rgb);
            enc.set_depth(png::BitDepth::Eight);
            let mut w = enc.write_header().unwrap();
            let mut data = Vec::new();
            for y in 0..height {
                for x in 0..width {
                    data.extend_from_slice(&pixel(x, y));
                }
            }
            w.write_image_data(&data).unwrap();
        }
        out
    }

    #[test]
    fn png_gradient_matches_go_vector_v_th_7() {
        // The Go test's 320×160 `color.RGBA{x, y, 128, 255}` page image, PNG-encoded.
        let img = png_rgb(320, 160, |x, y| [x as u8, y as u8, 128]);
        let t = decode_thumb(&img).unwrap();
        assert_eq!((t.width, t.height), (320, 160));
        assert_eq!(aether_core::b64::encode(&t.hash), "2jYKLJQEW5eBh3iId3cEcUjgdw==");
    }

    #[test]
    fn interlaced_png_hashes_like_the_progressive_one() {
        let f = |x: u32, y: u32| [(x * 7) as u8, (255 - y) as u8, ((x + y) * 3) as u8, (55 + (x * 200) / 249) as u8];
        let plain = decode_thumb(&png_rgba(250, 173, false, f)).unwrap();
        let adam7 = decode_thumb(&png_rgba(250, 173, true, f)).unwrap();
        assert_eq!(plain, adam7);
        // Contract V-TH-9: NRGBA gradient.
        assert_eq!(aether_core::b64::encode(&plain.hash), "o6iFG4opd3dfeHh3b3cHiXCHiIh4iHg=");
    }

    #[test]
    fn gif_first_frame_with_transparency() {
        let mut out = Vec::new();
        {
            let palette = [255u8, 0, 0, 0, 0, 255];
            let mut enc = gif::Encoder::new(&mut out, 4, 2, &palette).unwrap();
            let frame = gif::Frame {
                width: 4,
                height: 2,
                transparent: Some(1),
                buffer: std::borrow::Cow::Owned(vec![0, 0, 1, 1, 0, 1, 0, 1]),
                ..gif::Frame::default()
            };
            enc.write_frame(&frame).unwrap();
        }
        let t = decode_thumb(&out).unwrap();
        assert_eq!((t.width, t.height), (4, 2));
        assert_eq!(t.hash[2] >> 7, 1, "transparent pixels set the alpha flag");
        assert_eq!(t.hash[4] >> 7, 1, "4×2 is landscape");
    }

    #[test]
    fn oversized_unknown_and_truncated_images_have_no_thumbnail() {
        assert_eq!(decode_thumb(b"RIFF....WEBPVP8 "), Err(DecodeError::UnknownFormat));
        let img = png_rgb(8, 8, |_, _| [1, 2, 3]);
        assert!(decode_thumb(&img[..img.len() / 2]).is_err());
        // A PNG header announcing 8000×8000 (64 M pixels) is refused before any pixel is decoded.
        let mut huge = png_rgb(1, 1, |_, _| [0, 0, 0]);
        huge[16..20].copy_from_slice(&8000u32.to_be_bytes());
        huge[20..24].copy_from_slice(&8000u32.to_be_bytes());
        assert!(decode_thumb(&huge).is_err());
    }

    #[test]
    fn hostile_images_never_panic() {
        let png = png_rgb(6, 4, |x, y| [x as u8 * 40, y as u8 * 60, 7]);
        let interlaced = png_rgba(5, 5, true, |x, y| [x as u8, y as u8, 9, 200]);
        let mut gif = Vec::new();
        {
            let mut enc = gif::Encoder::new(&mut gif, 3, 2, &[255, 0, 0, 0, 0, 255]).unwrap();
            let frame =
                gif::Frame { width: 3, height: 2, buffer: vec![0, 1, 0, 1, 1, 0].into(), ..gif::Frame::default() };
            enc.write_frame(&frame).unwrap();
        }
        let jpeg = include_bytes!("../testdata/tiny.jpg");
        let progressive = include_bytes!("../testdata/tiny-progressive.jpg");
        assert!(decode_thumb(jpeg).is_ok() && decode_thumb(progressive).is_ok());
        let seeds: [&[u8]; 5] = [&png, &interlaced, &gif, jpeg, progressive];
        let mut rng = aether_core::fuzz::Rng::new(0x1a);
        rng.exercise(&seeds, 3000, 64, |b| {
            if let Ok(t) = decode_thumb(b) {
                assert!(u64::from(t.width) * u64::from(t.height) <= MAX_IMAGE_PIXELS);
            }
        });
    }
}
