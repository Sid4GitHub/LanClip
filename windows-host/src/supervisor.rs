use std::future::Future;
use std::panic::PanicHookInfo;
use std::time::{Duration, Instant};

/// Waits before restart 1, 2 and 3. After these the server is reported as stopped.
pub const RESTART_BACKOFF: [Duration; 3] = [
    Duration::from_secs(1),
    Duration::from_secs(5),
    Duration::from_secs(15),
];

/// A run this long counts as healthy, so earlier restarts are forgotten.
const HEALTHY_RUN: Duration = Duration::from_secs(600);

fn panic_message(info: &PanicHookInfo<'_>) -> String {
    let payload = info.payload();
    payload
        .downcast_ref::<&str>()
        .map(|s| s.to_string())
        .or_else(|| payload.downcast_ref::<String>().cloned())
        .unwrap_or_else(|| "non-string panic".into())
}

/// The release binary has no console, so panics would otherwise vanish.
pub fn install_panic_hook() {
    std::panic::set_hook(Box::new(|info| {
        let location = info
            .location()
            .map(|l| format!("{}:{}", l.file(), l.line()))
            .unwrap_or_else(|| "unknown".into());
        tracing::error!(location = %location, message = %panic_message(info), "Panic");
    }));
}

/// Runs `start` until its restarts are used up. A clean return, an error and a panic all
/// count as a stop, because the server is expected to run for the life of the process.
pub async fn supervise<F, Fut>(mut start: F, backoff: &[Duration])
where
    F: FnMut() -> Fut,
    Fut: Future<Output = std::io::Result<()>> + Send + 'static,
{
    let mut delays = backoff.iter();
    loop {
        let started = Instant::now();
        match tokio::spawn(start()).await {
            Ok(Ok(())) => tracing::error!("Server task exited unexpectedly"),
            Ok(Err(err)) => tracing::error!(error = %err, "Server task failed"),
            Err(err) => tracing::error!(panicked = err.is_panic(), "Server task aborted"),
        }
        if started.elapsed() >= HEALTHY_RUN {
            delays = backoff.iter();
        }
        let Some(delay) = delays.next() else {
            return;
        };
        tokio::time::sleep(*delay).await;
        tracing::warn!("Restarting server task");
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::Arc;

    #[tokio::test]
    async fn supervise_gives_up_after_bounded_restarts_for_errors_and_panics() {
        let runs = Arc::new(AtomicUsize::new(0));
        let counter = runs.clone();
        supervise(
            move || {
                let attempt = counter.fetch_add(1, Ordering::SeqCst);
                async move {
                    if attempt == 1 {
                        panic!("simulated server panic");
                    }
                    Err(std::io::Error::other("simulated server error"))
                }
            },
            &[Duration::ZERO; 3],
        )
        .await;
        // First run plus three restarts.
        assert_eq!(runs.load(Ordering::SeqCst), 4);
    }
}
