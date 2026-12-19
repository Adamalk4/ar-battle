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

/// Vertical offset (m) above target centre that counts as a headshot.
pub const HEADSHOT_OFFSET_M: f32 = 0.22;

/// Headshot + damage for a shot already confirmed as a hit.
///
/// Headshot: the ray's closest point to the target centre sits more than
/// 0.22 m above it. Falloff: full damage to `falloff_start_m`, then linear
/// to 60% at `range_m`. Mirrors `shotDamage` in cloudflare/src/index.ts.
#[allow(clippy::too_many_arguments)]
pub fn shot_damage(
    origin: Vec3,
    direction: Vec3,
    target_pos: Vec3,
    body_damage: i32,
    headshot_damage: i32,
    falloff_start_m: f32,
    range_m: f32,
    max_allowed_damage: i32,
) -> (bool, i32) {
    let aim = normalize(direction);
    let to_target = sub(target_pos, origin);
    let distance = length(to_target);
    let t = dot(to_target, aim);
    let closest_y = origin[1] + aim[1] * t;
    let headshot = closest_y - target_pos[1] > HEADSHOT_OFFSET_M;
    let base = if headshot { headshot_damage } else { body_damage };
    let factor = if distance <= falloff_start_m {
        1.0
    } else {
        (1.0 - 0.4 * (distance - falloff_start_m) / (range_m - falloff_start_m)).max(0.6)
    };
    let damage = ((base as f32 * factor).round() as i32).max(1).min(max_allowed_damage);
    (headshot, damage)
}

#[cfg(test)]
mod tests {
    use super::*;

    const RADIUS: f32 = 0.45;
    const RANGE: f32 = 25.0;
    const TOL: f32 = 0.055;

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
        // Angle ~ atan(0.15/8) ≈ 0.0187 rad, inside the 0.055 tolerance.
        assert!(ray_hits_sphere(origin, dir, target, RADIUS, RANGE, TOL));
    }

    #[test]
    fn tolerance_alone_hits_beyond_marker_radius() {
        // 1.0 m lateral at 20 m: outside the 0.45 m sphere, but the aim
        // angle atan(1/20) ≈ 0.050 rad is inside the 0.055 tolerance.
        let origin = [0.0, 0.0, 0.0];
        let dir = [0.0, 0.0, -1.0];
        assert!(ray_hits_sphere(origin, dir, [1.0, 0.0, -20.0], RADIUS, RANGE, TOL));
        // atan(1.2/20) ≈ 0.060 rad is outside tolerance and the sphere.
        assert!(!ray_hits_sphere(origin, dir, [1.2, 0.0, -20.0], RADIUS, RANGE, TOL));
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
        // Entry point is 8 - 0.45 = 7.55 along the ray.
        assert!((hit - 7.55).abs() < 1e-3);
    }

    #[test]
    fn degenerate_direction_falls_back_to_forward() {
        assert_eq!(normalize([0.0, 0.0, 0.0]), [0.0, 0.0, -1.0]);
    }

    // Pistol damage: body 18, headshot 36, falloff past 12 m to 60% at 25 m.
    fn dmg(origin: Vec3, dir: Vec3, target: Vec3) -> (bool, i32) {
        shot_damage(origin, dir, target, 18, 36, 12.0, 25.0, 110)
    }

    #[test]
    fn body_shot_full_damage_close() {
        // Centre-mass at 6 m: no falloff, not a headshot.
        assert_eq!(dmg([0.0, 1.5, 0.0], [0.0, 0.0, -1.0], [0.0, 1.5, -6.0]), (false, 18));
    }

    #[test]
    fn aim_above_centre_is_headshot() {
        // Aiming 0.3 m above centre at 6 m: closest point ~0.30 m above
        // centre (> 0.22), so 36 damage with no falloff.
        assert_eq!(dmg([0.0, 1.5, 0.0], [0.0, 0.3, -6.0], [0.0, 1.5, -6.0]), (true, 36));
    }

    #[test]
    fn aim_slightly_above_centre_is_body() {
        // 0.15 m above centre stays under the 0.22 headshot line.
        assert_eq!(dmg([0.0, 1.5, 0.0], [0.0, 0.15, -6.0], [0.0, 1.5, -6.0]), (false, 18));
    }

    #[test]
    fn falloff_at_max_range_is_sixty_percent() {
        // 25 m: factor 0.6 -> body round(18*0.6)=11, headshot round(36*0.6)=22.
        assert_eq!(dmg([0.0, 0.0, 0.0], [0.0, 0.0, -1.0], [0.0, 0.0, -25.0]), (false, 11));
        assert_eq!(dmg([0.0, 0.0, 0.0], [0.0, 0.3, -25.0], [0.0, 0.0, -25.0]), (true, 22));
    }

    #[test]
    fn falloff_mid_range_and_boundary() {
        // Exactly 12 m: still full. 18.5 m: factor 0.8 -> round(18*0.8)=14.
        assert_eq!(dmg([0.0, 0.0, 0.0], [0.0, 0.0, -1.0], [0.0, 0.0, -12.0]), (false, 18));
        assert_eq!(dmg([0.0, 0.0, 0.0], [0.0, 0.0, -1.0], [0.0, 0.0, -18.5]), (false, 14));
    }

    #[test]
    fn smg_and_sniper_damage() {
        // SMG body 10/head 20, falloff 8->20 m: at 20 m factor 0.6 -> 6.
        let smg = |dir: Vec3, target: Vec3| {
            shot_damage([0.0, 0.0, 0.0], dir, target, 10, 20, 8.0, 20.0, 110)
        };
        assert_eq!(smg([0.0, 0.0, -1.0], [0.0, 0.0, -5.0]), (false, 10));
        assert_eq!(smg([0.0, 0.0, -1.0], [0.0, 0.0, -20.0]), (false, 6));
        // Sniper body 55/head 110, falloff 30->40 m: headshot close = 110
        // (one-shot kill), body at 40 m = round(55*0.6) = 33.
        let sniper = |dir: Vec3, target: Vec3| {
            shot_damage([0.0, 1.5, 0.0], dir, target, 55, 110, 30.0, 40.0, 110)
        };
        assert_eq!(sniper([0.0, 0.3, -6.0], [0.0, 1.5, -6.0]), (true, 110));
        assert_eq!(sniper([0.0, 0.0, -1.0], [0.0, 1.5, -40.0]), (false, 33));
    }
}