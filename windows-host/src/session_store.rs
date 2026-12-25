//! One worker thread owns every session save and delete, so they can never overtake each other.

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{self, RecvTimeoutError};
use std::sync::Arc;
use std::time::{Duration, Instant};

use anyhow::{anyhow, Result};
use thiserror::Error;

use crate::persistence::SessionBackend;
use crate::state::SessionState;

/// Pings arrive often, so their sequence numbers are written at most this often.
const LAZY_SAVE_DELAY: Duration = Duration::from_secs(2);

#[derive(Debug, Error)]
pub enum SaveError {
    /// The pairing was removed or replaced after this save was requested.
    #[error("session was replaced before it could be saved")]
    Stale,
    #[error("session could not be saved: {0}")]
    Failed(String),
}

type Ack<T> = Box<dyn FnOnce(T) + Send>;

enum Job {
    Save {
        generation: u64,
        session: SessionState,
        ack: Ack<Result<(), SaveError>>,
    },
    SaveSoon {
        generation: u64,
        session: SessionState,
    },
    Delete {
        generation: u64,
        ack: Ack<Result<()>>,
    },
    Flush {
        ack: Ack<()>,
    },
}

pub struct SessionStore {
    backend: Arc<dyn SessionBackend>,
    generation: Arc<AtomicU64>,
    jobs: mpsc::Sender<Job>,
}

impl SessionStore {
    pub fn new(backend: Arc<dyn SessionBackend>) -> Self {
        let generation = Arc::new(AtomicU64::new(0));
        let (jobs, rx) = mpsc::channel();
        let worker = Worker {
            backend: backend.clone(),
            generation: generation.clone(),
            saved: None,
            pending: None,
        };
        std::thread::Builder::new()
            .name("lanclip-session".into())
            .spawn(move || worker.run(rx))
            .expect("failed to start session worker thread");
        Self {
            backend,
            generation,
            jobs,
        }
    }

    pub fn load(&self) -> Result<Option<SessionState>> {
        self.backend.load()
    }

    /// Read this while holding the app state lock, together with the session it describes.
    pub fn generation(&self) -> u64 {
        self.generation.load(Ordering::SeqCst)
    }

    /// Invalidates every earlier save. Call while holding the app state write lock.
    pub fn next_generation(&self) -> u64 {
        self.generation.fetch_add(1, Ordering::SeqCst) + 1
    }

    pub async fn save(&self, generation: u64, session: SessionState) -> Result<(), SaveError> {
        let (tx, rx) = tokio::sync::oneshot::channel();
        let job = Job::Save {
            generation,
            session,
            ack: Box::new(move |res| {
                let _ = tx.send(res);
            }),
        };
        let stopped = || SaveError::Failed("session worker stopped".into());
        self.jobs.send(job).map_err(|_| stopped())?;
        rx.await.map_err(|_| stopped())?
    }

    pub fn save_soon(&self, generation: u64, session: SessionState) {
        if self
            .jobs
            .send(Job::SaveSoon {
                generation,
                session,
            })
            .is_err()
        {
            tracing::error!("Session worker stopped; sequence number not saved");
        }
    }

    /// Blocks until the file is gone or `timeout` passes. Never call from an async task.
    pub fn delete_blocking(&self, generation: u64, timeout: Duration) -> Result<()> {
        let (tx, rx) = mpsc::channel();
        let ack = Box::new(move |res| {
            let _ = tx.send(res);
        });
        self.jobs
            .send(Job::Delete { generation, ack })
            .map_err(|_| anyhow!("session worker stopped"))?;
        rx.recv_timeout(timeout)
            .map_err(|_| anyhow!("timed out removing the saved session"))?
    }

    /// Writes any delayed save now. Used on exit.
    pub fn flush_blocking(&self, timeout: Duration) {
        let (tx, rx) = mpsc::channel();
        let ack = Box::new(move |()| {
            let _ = tx.send(());
        });
        if self.jobs.send(Job::Flush { ack }).is_ok() {
            let _ = rx.recv_timeout(timeout);
        }
    }
}

struct Worker {
    backend: Arc<dyn SessionBackend>,
    generation: Arc<AtomicU64>,
    /// Generation and sequence number of the last successful save.
    saved: Option<(u64, u64)>,
    pending: Option<(u64, SessionState, Instant)>,
}

impl Worker {
    fn run(mut self, jobs: mpsc::Receiver<Job>) {
        loop {
            let next = match &self.pending {
                Some((_, _, due)) => {
                    jobs.recv_timeout(due.saturating_duration_since(Instant::now()))
                }
                None => jobs.recv().map_err(|_| RecvTimeoutError::Disconnected),
            };
            match next {
                Ok(Job::Save {
                    generation,
                    session,
                    ack,
                }) => ack(self.save(generation, &session)),
                Ok(Job::SaveSoon {
                    generation,
                    session,
                }) => {
                    // Keep the first deadline, so steady pings cannot postpone the write forever.
                    let due = match &self.pending {
                        Some((_, _, due)) => *due,
                        None => Instant::now() + LAZY_SAVE_DELAY,
                    };
                    self.pending = Some((generation, session, due));
                }
                Ok(Job::Delete { generation, ack }) => {
                    self.pending = None;
                    ack(self.delete(generation));
                }
                Ok(Job::Flush { ack }) => {
                    self.write_pending();
                    ack(());
                }
                Err(RecvTimeoutError::Timeout) => self.write_pending(),
                Err(RecvTimeoutError::Disconnected) => {
                    self.write_pending();
                    return;
                }
            }
        }
    }

    fn save(&mut self, generation: u64, session: &SessionState) -> Result<(), SaveError> {
        if generation != self.generation.load(Ordering::SeqCst) {
            return Err(SaveError::Stale);
        }
        if let Some((saved_generation, saved_seq)) = self.saved {
            // A higher number is already on disk, which protects this one too.
            if saved_generation == generation && session.window.highest() < saved_seq {
                return Ok(());
            }
        }
        self.backend
            .save(session)
            .map_err(|e| SaveError::Failed(format!("{e:#}")))?;
        self.saved = Some((generation, session.window.highest()));
        Ok(())
    }

    fn write_pending(&mut self) {
        if let Some((generation, session, _)) = self.pending.take() {
            if let Err(err @ SaveError::Failed(_)) = self.save(generation, &session) {
                tracing::error!(error = %err, "Failed to save sequence number after ping");
            }
        }
    }

    fn delete(&mut self, generation: u64) -> Result<()> {
        // A newer pairing already owns the file.
        if self.saved.is_some_and(|(saved, _)| saved > generation) {
            return Ok(());
        }
        self.backend.delete()?;
        self.saved = None;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::persistence::{FailingSessionBackend, MemorySessionBackend};
    use crate::session_keys::ReplayWindow;

    const WAIT: Duration = Duration::from_secs(5);

    fn session(seq: u64) -> SessionState {
        let mut session = SessionState::for_test([1; 16], [2; 32], None);
        session.window = ReplayWindow::starting_after(seq);
        session
    }

    fn saved_seq(store: &SessionStore) -> Option<u64> {
        store.load().unwrap().map(|s| s.window.highest())
    }

    #[tokio::test]
    async fn never_saves_a_lower_sequence_number_in_one_generation() {
        let store = SessionStore::new(Arc::new(MemorySessionBackend::default()));
        let generation = store.generation();
        store.save(generation, session(5)).await.unwrap();
        store.save(generation, session(3)).await.unwrap();
        assert_eq!(saved_seq(&store), Some(5));

        // A new pairing starts counting again from a low number.
        let generation = store.next_generation();
        store.save(generation, session(1)).await.unwrap();
        assert_eq!(saved_seq(&store), Some(1));
    }

    #[tokio::test]
    async fn save_from_before_an_unpair_is_rejected() {
        let store = SessionStore::new(Arc::new(MemorySessionBackend::default()));
        let old = store.generation();
        store.save(old, session(1)).await.unwrap();
        let new = store.next_generation();
        store.delete_blocking(new, WAIT).unwrap();
        assert!(matches!(
            store.save(old, session(2)).await,
            Err(SaveError::Stale)
        ));
        assert_eq!(saved_seq(&store), None);
    }

    #[tokio::test]
    async fn delayed_saves_are_flushed_and_dropped_by_unpair() {
        let store = SessionStore::new(Arc::new(MemorySessionBackend::default()));
        let generation = store.generation();
        store.save_soon(generation, session(4));
        store.save_soon(generation, session(6));
        store.flush_blocking(WAIT);
        assert_eq!(saved_seq(&store), Some(6));

        store.save_soon(generation, session(7));
        store
            .delete_blocking(store.next_generation(), WAIT)
            .unwrap();
        store.flush_blocking(WAIT);
        assert_eq!(saved_seq(&store), None);
    }

    #[tokio::test]
    async fn backend_errors_reach_the_caller() {
        let store = SessionStore::new(Arc::new(FailingSessionBackend));
        let generation = store.generation();
        assert!(matches!(
            store.save(generation, session(1)).await,
            Err(SaveError::Failed(_))
        ));
        assert!(store.delete_blocking(generation, WAIT).is_err());
    }
}
