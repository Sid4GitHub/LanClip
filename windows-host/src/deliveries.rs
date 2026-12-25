//! Remembers recent delivery results, so a retry gets the first answer instead of a second paste.

use std::collections::VecDeque;
use std::sync::Mutex;

use axum::http::StatusCode;
use tokio::sync::watch;

pub const DELIVERY_ID_LEN: usize = 16;
const MAX_REMEMBERED: usize = 64;

pub type DeliveryId = [u8; DELIVERY_ID_LEN];
/// Status and JSON body, as they go into the sealed response.
pub type Outcome = (StatusCode, Vec<u8>);
type Slot = watch::Receiver<Option<Outcome>>;

pub enum Begin {
    /// First time this ID is seen. The caller does the work and publishes the outcome.
    New(watch::Sender<Option<Outcome>>, Slot),
    /// Already done or still running.
    Repeat(Slot),
}

#[derive(Default)]
pub struct Deliveries(Mutex<VecDeque<(DeliveryId, Slot)>>);

impl Deliveries {
    pub fn begin(&self, id: DeliveryId) -> Begin {
        let mut recent = self.0.lock().unwrap_or_else(|e| e.into_inner());
        if let Some((_, slot)) = recent.iter().find(|(known, _)| *known == id) {
            return Begin::Repeat(slot.clone());
        }
        let (publish, slot) = watch::channel(None);
        if recent.len() == MAX_REMEMBERED {
            recent.pop_front();
        }
        recent.push_back((id, slot.clone()));
        Begin::New(publish, slot)
    }
}

/// Waits for the outcome. `None` means the worker died without publishing one.
pub async fn outcome(mut slot: Slot) -> Option<Outcome> {
    slot.wait_for(Option::is_some)
        .await
        .ok()
        .and_then(|value| value.clone())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn repeats_wait_for_the_first_result_and_memory_is_bounded() {
        let log = Deliveries::default();
        let Begin::New(publish, _) = log.begin([1; 16]) else {
            panic!("first use must be new");
        };
        let Begin::Repeat(slot) = log.begin([1; 16]) else {
            panic!("second use must be a repeat");
        };
        let waiting = tokio::spawn(outcome(slot));
        publish.send_replace(Some((StatusCode::OK, b"done".to_vec())));
        assert_eq!(
            waiting.await.unwrap(),
            Some((StatusCode::OK, b"done".to_vec()))
        );
        // The answer outlives the worker.
        drop(publish);
        let Begin::Repeat(slot) = log.begin([1; 16]) else {
            panic!("a finished delivery must stay remembered");
        };
        assert!(outcome(slot).await.is_some());

        for n in 2..=(MAX_REMEMBERED as u8 + 1) {
            log.begin([n; 16]);
        }
        assert_eq!(log.0.lock().unwrap().len(), MAX_REMEMBERED);
        assert!(matches!(log.begin([1; 16]), Begin::New(..)));
    }

    #[tokio::test]
    async fn a_dead_worker_does_not_block_its_waiters() {
        let log = Deliveries::default();
        let Begin::New(publish, slot) = log.begin([9; 16]) else {
            panic!("first use must be new");
        };
        drop(publish);
        assert!(outcome(slot).await.is_none());
    }
}
