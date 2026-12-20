//! A tiny bounded free-list of reusable (de)compression contexts.
//!
//! Contexts are created on demand and returned after use, so the pool never holds more contexts than the peak number
//! of concurrent callers, capped at `capacity`. The lock is held only for one `Vec::pop`/`Vec::push` of a pointer;
//! creating, using and dropping contexts all happen outside it.

use std::sync::{Mutex, MutexGuard, PoisonError};

pub(crate) struct Pool<T> {
    slots: Mutex<Vec<Box<T>>>,
    capacity: usize,
}

impl<T> Pool<T> {
    pub(crate) fn new(capacity: usize) -> Pool<T> {
        Pool { slots: Mutex::new(Vec::with_capacity(capacity)), capacity }
    }

    /// A pooled context, or `None` when every pooled context is in use (the caller then builds a fresh one).
    pub(crate) fn take(&self) -> Option<Box<T>> {
        self.lock().pop()
    }

    /// Returns a context for reuse; it is dropped (outside the lock) when the pool is already full.
    pub(crate) fn give(&self, item: Box<T>) {
        let rejected = {
            let mut slots = self.lock();
            if slots.len() < self.capacity {
                slots.push(item);
                None
            } else {
                Some(item)
            }
        };
        drop(rejected);
    }

    /// Number of idle pooled contexts.
    pub(crate) fn idle(&self) -> usize {
        self.lock().len()
    }

    fn lock(&self) -> MutexGuard<'_, Vec<Box<T>>> {
        // Nothing panics while the lock is held (pop/push of a pointer into pre-reserved space), so a poisoned lock
        // still guards a consistent free-list.
        self.slots.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

#[cfg(test)]
mod tests {
    use super::Pool;

    #[test]
    fn bounded_reuse() {
        let pool: Pool<u32> = Pool::new(2);
        assert!(pool.take().is_none());
        pool.give(Box::new(1));
        pool.give(Box::new(2));
        pool.give(Box::new(3));
        assert_eq!(pool.idle(), 2);
        let a = pool.take().map(|b| *b);
        let b = pool.take().map(|b| *b);
        assert_eq!((a, b), (Some(2), Some(1)));
        assert!(pool.take().is_none());
    }

    #[test]
    fn zero_capacity_never_retains() {
        let pool: Pool<u32> = Pool::new(0);
        pool.give(Box::new(1));
        assert_eq!(pool.idle(), 0);
        assert!(pool.take().is_none());
    }
}
