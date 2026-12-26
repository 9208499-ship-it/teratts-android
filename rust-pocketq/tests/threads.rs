//! 3.15: the number of threads changes without restarting the app (xn::threadpool::restart).
use std::collections::HashSet;
use std::sync::Mutex;

fn width() -> (usize, usize) {
    let seen = Mutex::new(HashSet::new());
    xn::threadpool::dispatch(|_, _| {
        seen.lock().unwrap().insert(std::thread::current().id());
        std::thread::sleep(std::time::Duration::from_millis(5));
    });
    let n = seen.lock().unwrap().len();
    (xn::threadpool::size(), n)
}

fn workers() -> usize {
    std::fs::read_dir("/proc/self/task").unwrap().flatten()
        .filter(|t| std::fs::read_to_string(t.path().join("comm")).unwrap_or_default().starts_with("xn-worker")).count()
}

#[test]
fn the_pool_follows_the_choice() {
    for n in [8, 2, 4, 1, 2] {
        xn::set_num_threads(n);
        xn::threadpool::restart();
        assert_eq!(width(), (n, n));
        // the old workers are gone, not left spinning
        for _ in 0..200 { if workers() == n - 1 { break } std::thread::sleep(std::time::Duration::from_millis(5)); }
        assert_eq!(workers(), n - 1);
    }
    // restarts while operators run on other threads: nothing hangs, every share is computed
    let stop = std::sync::atomic::AtomicBool::new(false);
    std::thread::scope(|s| {
        for _ in 0..2 {
            s.spawn(|| while !stop.load(std::sync::atomic::Ordering::Relaxed) {
                let sum = std::sync::atomic::AtomicUsize::new(0);
                xn::threadpool::par_range(1000, |i| { sum.fetch_add(i, std::sync::atomic::Ordering::Relaxed); });
                assert_eq!(sum.into_inner(), 499_500);
            });
        }
        for i in 0..300 { xn::set_num_threads(2 + i % 5); xn::threadpool::restart(); std::thread::sleep(std::time::Duration::from_millis(1)); }
        stop.store(true, std::sync::atomic::Ordering::Relaxed);
    });
}
