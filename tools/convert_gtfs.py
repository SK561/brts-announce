#!/usr/bin/env python3
"""
Convert agency=brt (Janmarg BRTS) and agency=municipal_bus (AMTS) data from
ahmedabad-transit-gtfs-pipeline into Android JSON assets for BRTS Announce.

Outputs:
  - app/src/main/assets/stops.json             (all 584 BRT + 4,774 AMTS stops)
  - app/src/main/assets/routes_index.json      (compact index of all 109 BRT + 772 AMTS routes)
  - app/src/main/assets/routes/<safe_id>.json  (one JSON file per route, 881 files total)

Audio slugs are shared across BRT and AMTS whenever stop names normalize identically
so duplicate station audio files are never created.
"""

from __future__ import annotations

import argparse
import json
import math
import re
import sys
from pathlib import Path

METERS_PER_DEG_LAT = 111_320.0


def slugify(name: str) -> str:
    """Create a deterministic, filesystem- and Android-asset-safe slug for a station name."""
    s = name.strip().lower()
    s = s.replace("&", " and ")
    s = re.sub(r"[^a-z0-9]+", "_", s)
    s = re.sub(r"_+", "_", s).strip("_")
    return s


def safe_filename(route_id: str) -> str:
    """Make a route_id safe as a flat Android asset filename (AMTS route IDs contain '/')."""
    s = re.sub(r"[^A-Za-z0-9_-]+", "_", route_id.strip())
    s = re.sub(r"_+", "_", s).strip("_")
    return s


def compute_bbox(points: list[tuple[float, float]]) -> dict[str, float] | None:
    if not points:
        return None
    lats = [p[0] for p in points]
    lons = [p[1] for p in points]
    return {
        "min_lat": round(min(lats), 6),
        "max_lat": round(max(lats), 6),
        "min_lon": round(min(lons), 6),
        "max_lon": round(max(lons), 6),
    }


def _perp_dist_m(
    p: tuple[float, float],
    a: tuple[float, float],
    b: tuple[float, float],
) -> float:
    """Approximate perpendicular distance in meters from point p to segment a-b."""
    scale_lon = METERS_PER_DEG_LAT * math.cos(math.radians(p[0]))
    ax = (a[1] - p[1]) * scale_lon
    ay = (a[0] - p[0]) * METERS_PER_DEG_LAT
    bx = (b[1] - p[1]) * scale_lon
    by = (b[0] - p[0]) * METERS_PER_DEG_LAT
    dx = bx - ax
    dy = by - ay
    seg_sq = dx * dx + dy * dy
    if seg_sq < 1e-6:
        return math.hypot(ax, ay)
    t = max(0.0, min(1.0, -(ax * dx + ay * dy) / seg_sq))
    return math.hypot(ax + t * dx, ay + t * dy)


def simplify_polyline(points: list[tuple[float, float]], tolerance_m: float = 8.0) -> list[list[float]]:
    """Iterative Douglas-Peucker simplification to keep APK size small and matching fast."""
    n = len(points)
    if n <= 2:
        return [[round(p[0], 6), round(p[1], 6)] for p in points]

    keep = [False] * n
    keep[0] = True
    keep[-1] = True
    stack = [(0, n - 1)]
    while stack:
        start, end = stack.pop()
        if end - start <= 1:
            continue
        max_d = -1.0
        max_idx = -1
        a = points[start]
        b = points[end]
        for i in range(start + 1, end):
            d = _perp_dist_m(points[i], a, b)
            if d > max_d:
                max_d = d
                max_idx = i
        if max_d > tolerance_m and max_idx != -1:
            keep[max_idx] = True
            stack.append((start, max_idx))
            stack.append((max_idx, end))

    return [[round(points[i][0], 6), round(points[i][1], 6)] for i in range(n) if keep[i]]


def normalize_agency(raw_agency: str) -> str:
    if raw_agency == "brt":
        return "brt"
    if raw_agency == "municipal_bus":
        return "amts"
    return raw_agency


def main() -> int:
    parser = argparse.ArgumentParser(description="Convert Ahmedabad BRT + AMTS GTFS JSON to Android assets.")
    parser.add_argument(
        "--source",
        required=True,
        type=Path,
        help="Path to ahmedabad-transit-gtfs-pipeline repo root (containing data/normalized/).",
    )
    parser.add_argument(
        "--out",
        default=Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "assets",
        type=Path,
        help="Target Android assets directory.",
    )
    parser.add_argument(
        "--agencies",
        default="brt,municipal_bus",
        help="Comma-separated upstream agency IDs to include.",
    )
    parser.add_argument(
        "--simplify-m",
        type=float,
        default=8.0,
        help="Douglas-Peucker simplification tolerance in meters for route geometry.",
    )
    args = parser.parse_args()

    wanted_agencies = {a.strip() for a in args.agencies.split(",") if a.strip()}
    norm_dir = args.source / "data" / "normalized"
    stops_path = norm_dir / "stops.json"
    routes_path = norm_dir / "routes.json"

    if not stops_path.is_file() or not routes_path.is_file():
        print(f"ERROR: Could not find stops.json / routes.json in {norm_dir}", file=sys.stderr)
        return 1

    with stops_path.open("r", encoding="utf-8") as f:
        all_stops = json.load(f)
    with routes_path.open("r", encoding="utf-8") as f:
        all_routes = json.load(f)

    stops_raw = [s for s in all_stops if s.get("agency") in wanted_agencies]
    routes_raw = [r for r in all_routes if r.get("agency") in wanted_agencies]

    # Build deterministic, collision-free slugs SHARED across agencies.
    # Process BRT first so all 195 existing BRT slugs remain 100% identical.
    name_to_slug: dict[str, str] = {}
    slug_to_name: dict[str, str] = {}
    stops_sorted = sorted(
        stops_raw,
        key=lambda x: (0 if x.get("agency") == "brt" else 1, x["stop_id"]),
    )
    for s in stops_sorted:
        name = s["name"].strip()
        slug = slugify(name)
        if not slug:
            slug = slugify(s["stop_id"])
        if name in name_to_slug:
            continue
        if slug in slug_to_name and slug_to_name[slug] != name:
            # Merge case/punctuation variants that produce the same spoken slug
            # (e.g. "Maninagar" vs "maninagar" or "A & B" vs "A and B")
            # so we never generate duplicate audio for identical spoken names.
            name_to_slug[name] = slug
            continue
        name_to_slug[name] = slug
        slug_to_name[slug] = name

    # Track stop IDs used in at least one route
    route_used_stop_ids: set[str] = set()
    for r in routes_raw:
        for item in r.get("stop_sequence", []):
            route_used_stop_ids.add(item["stop_id"])

    # Build stops.json
    stops_by_id: dict[str, dict] = {}
    stops_out: list[dict] = []
    for s in stops_sorted:
        sid = s["stop_id"]
        agency = normalize_agency(s["agency"])
        name = s["name"].strip()
        lat = s.get("lat")
        lon = s.get("lon")
        has_coords = lat is not None and lon is not None
        entry = {
            "stop_id": sid,
            "agency": agency,
            "name": name,
            "audio_slug": name_to_slug[name],
            "lat": round(float(lat), 7) if has_coords else None,
            "lon": round(float(lon), 7) if has_coords else None,
            "has_coords": has_coords,
            "in_route": sid in route_used_stop_ids,
        }
        stops_out.append(entry)
        stops_by_id[sid] = entry

    # Prepare output dir
    routes_out_dir = args.out / "routes"
    routes_out_dir.mkdir(parents=True, exist_ok=True)
    for stale in routes_out_dir.glob("*.json"):
        stale.unlink()

    # Build one JSON file per route + routes_index.json
    used_filenames: set[str] = set()
    routes_index: list[dict] = []
    raw_geom_pts = 0
    kept_geom_pts = 0

    for r in sorted(routes_raw, key=lambda x: (0 if x.get("agency") == "brt" else 1, x["route_id"])):
        rid = r["route_id"]
        agency = normalize_agency(r["agency"])
        base_name = safe_filename(rid)
        file_stem = base_name
        counter = 2
        while file_stem in used_filenames:
            file_stem = f"{base_name}_{counter}"
            counter += 1
        used_filenames.add(file_stem)
        file_name = f"{file_stem}.json"

        seq_out: list[dict] = []
        bbox_points: list[tuple[float, float]] = []

        for item in sorted(r.get("stop_sequence", []), key=lambda x: x["sequence"]):
            sid = item["stop_id"]
            st = stops_by_id.get(sid)
            if st is None:
                raise ValueError(f"Route {rid} references unknown stop_id {sid}")
            lat = st["lat"]
            lon = st["lon"]
            if lat is not None and lon is not None:
                bbox_points.append((lat, lon))
            seq_out.append({
                "seq": int(item["sequence"]),
                "stop_id": sid,
                "name": st["name"],
                "audio_slug": st["audio_slug"],
                "lat": lat,
                "lon": lon,
                "median_minutes_to_next": item.get("median_minutes_to_next"),
            })

        geom_raw = r.get("geometry")
        geom_pts: list[tuple[float, float]] = []
        if isinstance(geom_raw, dict) and geom_raw.get("type") == "LineString":
            for coord in geom_raw.get("coordinates", []):
                if isinstance(coord, list) and len(coord) >= 2:
                    lon_v, lat_v = float(coord[0]), float(coord[1])
                    geom_pts.append((lat_v, lon_v))
                    bbox_points.append((lat_v, lon_v))

        raw_geom_pts += len(geom_pts)
        geometry_out = simplify_polyline(geom_pts, args.simplify_m) if geom_pts else []
        kept_geom_pts += len(geometry_out)

        bbox = compute_bbox(bbox_points)
        route_doc = {
            "route_id": rid,
            "agency": agency,
            "route_code": r.get("route_code") or rid,
            "customer_route_code": r.get("customer_route_code") or r.get("route_code") or rid,
            "headsign": (r.get("headsign") or "").strip(),
            "variant": r.get("variant") or "NORMAL",
            "start_stop_id": r.get("start_stop_id"),
            "end_stop_id": r.get("end_stop_id"),
            "first_departure": r.get("first_departure"),
            "last_departure": r.get("last_departure"),
            "operating_days": r.get("operating_days", []),
            "bbox": bbox,
            "stops": seq_out,
            "geometry": geometry_out,
        }

        with (routes_out_dir / file_name).open("w", encoding="utf-8") as f:
            json.dump(route_doc, f, ensure_ascii=False, separators=(",", ":"))

        routes_index.append({
            "route_id": rid,
            "agency": agency,
            "file": f"routes/{file_name}",
            "route_code": route_doc["route_code"],
            "headsign": route_doc["headsign"],
            "stop_count": len(seq_out),
            "bbox": bbox,
            "has_geometry": len(geometry_out) > 1,
            "stop_ids": [s["stop_id"] for s in seq_out if s["lat"] is not None and s["lon"] is not None],
        })

    # Write stops.json
    brt_stops_cnt = sum(1 for s in stops_out if s["agency"] == "brt")
    amts_stops_cnt = sum(1 for s in stops_out if s["agency"] == "amts")
    with (args.out / "stops.json").open("w", encoding="utf-8") as f:
        json.dump(
            {
                "source": "https://github.com/notnamansinha/ahmedabad-transit-gtfs-pipeline",
                "license": "MIT (code/data) + ODbL (OpenStreetMap derived coordinates)",
                "agencies": ["brt", "amts"],
                "stop_count": len(stops_out),
                "brt_stop_count": brt_stops_cnt,
                "amts_stop_count": amts_stops_cnt,
                "stops_with_coords": sum(1 for s in stops_out if s["has_coords"]),
                "stops": stops_out,
            },
            f,
            ensure_ascii=False,
            separators=(",", ":"),
        )

    # Write routes_index.json
    brt_routes_cnt = sum(1 for r in routes_index if r["agency"] == "brt")
    amts_routes_cnt = sum(1 for r in routes_index if r["agency"] == "amts")
    with (args.out / "routes_index.json").open("w", encoding="utf-8") as f:
        json.dump(
            {
                "source": "https://github.com/notnamansinha/ahmedabad-transit-gtfs-pipeline",
                "agencies": ["brt", "amts"],
                "route_count": len(routes_index),
                "brt_route_count": brt_routes_cnt,
                "amts_route_count": amts_routes_cnt,
                "routes": routes_index,
            },
            f,
            ensure_ascii=False,
            separators=(",", ":"),
        )

    brt_slugs = {s["audio_slug"] for s in stops_out if s["agency"] == "brt" and s["in_route"]}
    amts_slugs = {s["audio_slug"] for s in stops_out if s["agency"] == "amts" and s["in_route"]}
    shared_slugs = brt_slugs & amts_slugs
    new_amts_slugs = amts_slugs - brt_slugs

    print(f"Stops: {len(stops_out)} total (BRT={brt_stops_cnt}, AMTS={amts_stops_cnt}, geocoded={sum(1 for s in stops_out if s['has_coords'])})")
    print(f"Routes: {len(routes_index)} total (BRT={brt_routes_cnt}, AMTS={amts_routes_cnt}) -> {routes_out_dir}")
    print(f"Geometry simplified ({args.simplify_m}m): {raw_geom_pts} -> {kept_geom_pts} pts ({100*kept_geom_pts/max(1,raw_geom_pts):.1f}%)")
    print(f"Audio slugs (routed): BRT={len(brt_slugs)}, AMTS={len(amts_slugs)}, SHARED={len(shared_slugs)}, NEW AMTS-only={len(new_amts_slugs)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
