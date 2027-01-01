// Compile the exact production Rust implementation, not a rewritten baseline.
#[path = "../src/lib.rs"]
mod original;
use std::{hint::black_box, time::Instant};

#[link(name = "framedial_blood")]
extern "C" {
    fn framedial_blood_tenengrad(p: *const i32, n: usize, w: i32, h: i32, l: i32, t: i32, r: i32, b: i32) -> f64;
    fn blood_last_trap_code() -> i32;
}

fn blood(p: &[i32], w: i32, h: i32, roi: [i32; 4]) -> f64 {
    let v = unsafe { framedial_blood_tenengrad(p.as_ptr(), p.len(), w, h, roi[0], roi[1], roi[2], roi[3]) };
    assert_eq!(unsafe { blood_last_trap_code() }, 0, "Blood trapped");
    assert!(v.is_finite());
    v
}
fn rust(p: &[i32], w: i32, h: i32, roi: [i32;4]) -> f64 {
    if w <= 0 || h <= 0 { return 0.0; }
    original::tenengrad_score(p, w as usize, h as usize, roi[0], roi[1], roi[2], roi[3])
}

fn pixels(w: i32, h: i32, kind: usize) -> Vec<i32> {
    let mut random = 0x9e3779b9u32;
    (0..h).flat_map(|y| (0..w).map(move |x| (x,y))).map(|(x,y)| {
        random ^= random << 13; random ^= random >> 17; random ^= random << 5;
        let stripe = if x < w/2 { 0 } else { 255 };
        let v = match kind {
            0 => 128,
            1 => stripe,
            2 => (x*3 + y*5) % 256,
            3 => if (x/9+y/11)%2 == 0 { 32 } else { 224 },
            4 => ((x*53/w + y*79/h)*2).min(255),
            _ => (random & 255) as i32,
        } as u32;
        let rgb = if kind == 5 { random & 0xffffff } else { v*0x010101 };
        (0xff000000 | rgb) as i32
    }).collect()
}
fn main() {
    let mut cases = 0;
    for (w,h) in [(8,8),(9,11),(33,17),(90,91),(180,181),(360,640),(640,360),(1920,1080),(1080,1920)] {
        for kind in 0..6 {
            let p = pixels(w,h,kind);
            for roi in [[0,0,w,h],[-99,-99,w+99,h+99],[w/4,h/5,3*w/4,4*h/5],[w-1,h-1,-2,-2],[2,2,4,4]] {
                let a = rust(&p,w,h,roi); let b = blood(&p,w,h,roi);
                assert_eq!(a.to_bits(),b.to_bits(),"score mismatch {w}x{h}, kind={kind}, roi={roi:?}");
                cases += 1;
            }
        }
    }
    for (p,w,h) in [(vec![],0,0),(vec![0;63],8,8),(vec![0;64],8,-8),(vec![],i32::MAX,i32::MAX)] {
        assert_eq!(rust(&p,w,h,[0,0,w,h]).to_bits(),blood(&p,w,h,[0,0,w,h]).to_bits()); cases += 1;
    }
    println!("PARITY: {cases} exact score checks passed");
    let frames: Vec<_> = (0..6).map(|k| pixels(640,360,k)).collect();
    let rois = [[0,0,640,360],[160,90,480,270],[30,40,380,320]];
    let work = |engine:fn(&[i32],i32,i32,[i32;4])->f64| {
        let start=Instant::now(); let mut total=0.0;
        for _ in 0..200 {
            for p in &frames { for roi in rois { total+=black_box(engine(black_box(p),640,360,black_box(roi))); } }
        }
        (start.elapsed().as_secs_f64()*1000.0,total)
    };
    let _=work(rust); let _=work(blood);
    let mut rt=vec![]; let mut bt=vec![];
    for trial in 0..7 {
        let (r,b)=if trial%2==0 { (work(rust),work(blood)) } else { let b=work(blood); (work(rust),b) };
        assert_eq!(r.1.to_bits(),b.1.to_bits());
        println!("trial {trial}, rust_ms={:.3}, blood_ms={:.3}, checksum={:.3}",r.0,b.0,r.1);
        rt.push(r.0); bt.push(b.0);
    }
    rt.sort_by(f64::total_cmp); bt.sort_by(f64::total_cmp);
    println!("MEDIAN: Rust {:.3} ms, Blood {:.3} ms, Rust/Blood {:.3}x (3600 calls/trial)",rt[3],bt[3],rt[3]/bt[3]);
}
