//! Immutable, bounded chunk snapshots and the first native CPU compute kernel.
//!
//! This module deliberately accepts copied block-state IDs only. It never
//! accesses Minecraft objects and cannot publish results into a live world.
//! The Fabric/JVM snapshot adapter and validated commit path are separate work.

use rayon::prelude::*;
use std::error::Error;
use std::fmt::{Display, Formatter};

/// Maximum number of cells accepted in one snapshot (16 * 16 * 512).
pub const MAX_SNAPSHOT_CELLS: usize = 131_072;

/// Immutable block-state snapshot in Y-major, then Z, then X order.
/// State ID zero is treated as air by the initial summary kernel.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChunkSnapshot {
    width: u16,
    depth: u16,
    min_y: i32,
    height: u16,
    block_state_ids: Vec<u32>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ChunkSnapshotError {
    ZeroDimension,
    TooManyCells,
    YRangeOverflow,
    IncorrectBlockCount { expected: usize, actual: usize },
}

impl Display for ChunkSnapshotError {
    fn fmt(&self, f: &mut Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::ZeroDimension => f.write_str("snapshot dimensions must be non-zero"),
            Self::TooManyCells => write!(f, "snapshot exceeds {MAX_SNAPSHOT_CELLS} cells"),
            Self::YRangeOverflow => {
                f.write_str("snapshot Y range exceeds signed 32-bit coordinates")
            }
            Self::IncorrectBlockCount { expected, actual } => {
                write!(f, "snapshot requires {expected} block IDs, got {actual}")
            }
        }
    }
}

impl Error for ChunkSnapshotError {}

impl ChunkSnapshot {
    pub fn new(
        width: u16,
        depth: u16,
        min_y: i32,
        height: u16,
        block_state_ids: Vec<u32>,
    ) -> Result<Self, ChunkSnapshotError> {
        if width == 0 || depth == 0 || height == 0 {
            return Err(ChunkSnapshotError::ZeroDimension);
        }
        let expected = usize::from(width)
            .checked_mul(usize::from(depth))
            .and_then(|area| area.checked_mul(usize::from(height)))
            .filter(|count| *count <= MAX_SNAPSHOT_CELLS)
            .ok_or(ChunkSnapshotError::TooManyCells)?;
        if min_y.checked_add(i32::from(height) - 1).is_none() {
            return Err(ChunkSnapshotError::YRangeOverflow);
        }
        if block_state_ids.len() != expected {
            return Err(ChunkSnapshotError::IncorrectBlockCount {
                expected,
                actual: block_state_ids.len(),
            });
        }
        Ok(Self {
            width,
            depth,
            min_y,
            height,
            block_state_ids,
        })
    }

    #[must_use]
    pub const fn width(&self) -> u16 {
        self.width
    }

    #[must_use]
    pub const fn depth(&self) -> u16 {
        self.depth
    }

    #[must_use]
    pub const fn min_y(&self) -> i32 {
        self.min_y
    }

    #[must_use]
    pub const fn height(&self) -> u16 {
        self.height
    }

    fn index(&self, x: usize, y: usize, z: usize) -> usize {
        (y * usize::from(self.depth) + z) * usize::from(self.width) + x
    }
}

/// Per-column summary produced from an immutable snapshot.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ChunkColumnSummary {
    pub x: u16,
    pub z: u16,
    /// Highest non-air block's world-space Y coordinate.
    pub top_non_air_y: Option<i32>,
    pub non_air_blocks: u32,
}

/// Computes independent X/Z column summaries in parallel using Rayon.
///
/// The output is deterministic and ordered by Z, then X regardless of worker
/// scheduling. The source snapshot is immutable for the entire computation.
#[must_use]
pub fn summarize_chunk_columns(snapshot: &ChunkSnapshot) -> Vec<ChunkColumnSummary> {
    let width = usize::from(snapshot.width);
    let depth = usize::from(snapshot.depth);
    (0..depth * width)
        .into_par_iter()
        .map(|column| {
            let z = column / width;
            let x = column % width;
            let mut top_non_air_y = None;
            let mut non_air_blocks = 0_u32;
            for local_y in (0..usize::from(snapshot.height)).rev() {
                if snapshot.block_state_ids[snapshot.index(x, local_y, z)] != 0 {
                    non_air_blocks += 1;
                    if top_non_air_y.is_none() {
                        top_non_air_y = Some(snapshot.min_y + local_y as i32);
                    }
                }
            }
            ChunkColumnSummary {
                x: x as u16,
                z: z as u16,
                top_non_air_y,
                non_air_blocks,
            }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn computes_column_summaries_in_stable_z_then_x_order() {
        // 2x1 columns, three vertical cells, Y-major then Z then X.
        let snapshot = ChunkSnapshot::new(
            2,
            1,
            -4,
            3,
            vec![
                1, 0, // y=-4
                0, 2, // y=-3
                3, 0, // y=-2
            ],
        )
        .unwrap();

        assert_eq!(
            summarize_chunk_columns(&snapshot),
            vec![
                ChunkColumnSummary {
                    x: 0,
                    z: 0,
                    top_non_air_y: Some(-2),
                    non_air_blocks: 2
                },
                ChunkColumnSummary {
                    x: 1,
                    z: 0,
                    top_non_air_y: Some(-3),
                    non_air_blocks: 1
                },
            ]
        );
    }

    #[test]
    fn empty_columns_have_no_surface() {
        let snapshot = ChunkSnapshot::new(2, 2, 0, 2, vec![0; 8]).unwrap();
        assert!(
            summarize_chunk_columns(&snapshot)
                .iter()
                .all(|column| { column.top_non_air_y.is_none() && column.non_air_blocks == 0 })
        );
    }

    #[test]
    fn rejects_invalid_or_unbounded_snapshots() {
        assert_eq!(
            ChunkSnapshot::new(0, 1, 0, 1, vec![]).unwrap_err(),
            ChunkSnapshotError::ZeroDimension
        );
        assert_eq!(
            ChunkSnapshot::new(16, 16, 0, 513, vec![]).unwrap_err(),
            ChunkSnapshotError::TooManyCells
        );
        assert_eq!(
            ChunkSnapshot::new(2, 1, 0, 1, vec![1]).unwrap_err(),
            ChunkSnapshotError::IncorrectBlockCount {
                expected: 2,
                actual: 1
            }
        );
        assert_eq!(
            ChunkSnapshot::new(1, 1, i32::MAX, 2, vec![1, 2]).unwrap_err(),
            ChunkSnapshotError::YRangeOverflow
        );
    }
}
