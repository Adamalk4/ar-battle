//! Authoritative hit-detection math.
//!
//! This mirrors `com.arbattle.game.math.Ray` on the Android client **exactly**. The two
//! implementations must stay in sync: the client uses it for instant visual prediction,
//! the server uses it to decide whether damage is applied. If they diverge, players will
//! see "hit" feedback that the server rejects.
//!
//! All maths is in arena space (see the client's `ArenaTransform` docs).

/// 3D vector helpers (arena space, metres).
pub type Vec3 = [f32; 3];

pub fn sub(a: Vec3, b: Vec3) -> Vec3 {
    [a[0] - b[0], a[1] - b[1], a[2] - b[2]]
}

pub fn dot(a: Vec3, b: Vec3) -> f32 {
    a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
}

pub fn length_sq(a: Vec3) -> f32 {
    dot(a, a)
}

pub fn length(a: Vec3) -> f32 {
    length_sq(a).sqrt()
}

pub fn normalize(a: Vec3) -> Vec3 {
    let len = length(a);
    if len < 1e-5 {
        // Matches the client's fallback for a degenerate direction.
        [0.0, 0.0, -1.0]
    } else {
        [a[0] / len, a[1] / len, a[2] / len]
    }
}

/// Ray-sphere intersection. Returns the **entry** distance along the ray, or `None` on a
/// miss. The ray direction must already be normalised.
pub fn ray_intersect_sphere(origin: Vec3, direction: Vec3, center: Vec3, radius: f32) -> Option<f32> {
    let to_center = sub(center, origin);
    let projection = dot(to_center, direction);
    if projection < 0.0 {
        return None; // sphere is behind the ray
    }

    let perpendicular_sq = length_sq(to_center) - projection * projection;
    let radius_sq = radius * radius;
    if perpendicular_sq > radius_sq {
        return None;
    }

    let offset = (radius_sq - perpendicular_sq).max(0.0).sqrt();
    Some((projection - offset).max(0.0))
}

/// Full hit test used for shot validation.
///
/// A shot counts as a hit when either:
///  - the aim is within `angular_tolerance` radians of the target direction, or
///  - the ray geometrically intersects the marker sphere within `max_range`.
///
/// Shots beyond `max_range` never hit, regardless of aim.
pub fn ray_hits_sphere(
    origin: Vec3,
    direction: Vec3,
    center: Vec3,
    radius: f32,
    max_range: f32,
    angular_tolerance: f32,
) -> bool {
    let to_center = sub(center, origin);
    let distance = length(to_center);
    if distance > max_range {
        return false;
    }

    let forward = normalize(direction);
    let toward = normalize(to_center);
    let cos_angle = dot(forward, toward).clamp(-1.0, 1.0);
    let angle = cos_angle.acos();
    if angle <= angular_tolerance {
        return true;
    }

    match ray_intersect_sphere(origin, forward, center, radius) {
        Some(hit) => hit <= max_range,
        None => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const RADIUS: f32 = 0.35;
    const RANGE: f32 = 25.0;
    const TOL: f32 = 0.03;

    #[test]
    fn straight_shot_hits() {
        let origin = [0.0, 0.0, 0.0];
        let dir = [0.0, 0.0, -1.0];
        let target = [0.0, 0.0, -8.0];
        assert!(ray_hits_sphere(origin, dir, target, RADIUS, RANGE, TOL));
    }

    #[test]
    fn shot_behind_player_misses() {
        let origin = [0.0, 0.0, 0.0];
        let dir = [0.0, 0.0, -1.0];
        let target = [0.0, 0.0, 8.0]; // behind
        assert!(!ray_hits_sphere(origin, dir, target, RADIUS, RANGE, TOL));
    }

    #[test]
    fn shot_beyond_range_misses() {
        let origin = [0.0, 0.0, 0.0];
        let dir = [0.0, 0.0, -1.0];
        let target = [0.0, 0.0, -60.0];
        assert!(!ray_hits_sphere(origin, dir, target, RADIUS, RANGE, TOL));
    }

    #[test]
    fn slight_aim_offset_within_tolerance_hits() {
        let origin = [0.0, 0.0, 0.0];
        let dir = [0.0, 0.0, -1.0];
        let target = [0.15, 0.0, -8.0]; // small lateral offset
        // Angle ~ atan(0.15/8) ≈ 0.0187 rad, inside the 0.03 tolerance.
        assert!(ray_hits_sphere(origin, dir, target, RADIUS, RANGE, TOL));
    }

    #[test]
    fn large_aim_offset_misses() {
        let origin = [0.0, 0.0, 0.0];
        let dir = [0.0, 0.0, -1.0];
        let target = [4.0, 0.0, -8.0]; // ~26 degrees off
        assert!(!ray_hits_sphere(origin, dir, target, RADIUS, RANGE, TOL));
    }

    #[test]
    fn intersect_returns_entry_distance() {
        let origin = [0.0, 0.0, 0.0];
        let dir = [0.0, 0.0, -1.0];
        let target = [0.0, 0.0, -8.0];
        let hit = ray_intersect_sphere(origin, dir, target, RADIUS).unwrap();
        // Entry point is 8 - 0.35 = 7.65 along the ray.
        assert!((hit - 7.65).abs() < 1e-3);
    }

    #[test]
    fn degenerate_direction_falls_back_to_forward() {
        assert_eq!(normalize([0.0, 0.0, 0.0]), [0.0, 0.0, -1.0]);
    }
}