#!/usr/bin/env python3
"""
Convert agency=brt data from ahmedabad-transit-gtfs-pipeline into
Android JSON assets for BRTS Announce.

Outputs:
  - app/src/main/assets/stops.json            (all 584 BRT stops)
  - app/src/main/assets/routes_index.json     (compact index of 109 routes)
  - app/src/main/assets/routes/<route_id>.json (one file per route, 109 files)
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path


def slugify(name: str) -> str:
    """Create a deterministic, filesystem- and Android-asset-safe slug for a station name."""
    s = name.strip().lower()
    s = s.replace("&", " and ")
    s = re.sub(r"[^a-z0-9]+", "_", s)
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


def main() -> int:
    parser = argparse.ArgumentParser(description="Convert Ahmedabad BRT GTFS JSON to Android assets.")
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
    args = parser.parse_args()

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

    brt_stops_raw = [s for s in all_stops if s.get("agency") == "brt"]
    brt_routes_raw = [r for r in all_routes if r.get("agency") == "brt"]

    # Validate unique slugs across BRT stop names
    name_to_slug: dict[str, str] = {}
    slug_to_name: dict[str, str] = {}
    for s in sorted(brt_stops_raw, key=lambda x: x["stop_id"]):
        name = s["name"].strip()
        slug = slugify(name)
        if name in name_to_slug:
            continue
        if slug in slug_to_name and slug_to_name[slug] != name:
            # Ensure collision-free slug
            idx = 2
            candidate = f"{slug}_{idx}"
            while candidate in slug_to_name:
                idx += 1
                candidate = f"{slug}_{idx}"
            slug = candidate
        name_to_slug[name] = slug
        slug_to_name[slug] = name

    # Track which stop IDs are referenced by at least one route
    route_used_stop_ids: set[str] = set()
    for r in brt_routes_raw:
        for item in r.get("stop_sequence", []):
            route_used_stop_ids.add(item["stop_id"])

    # Build stops.json (all 584 BRT stops)
    stops_by_id: dict[str, dict] = {}
    stops_out: list[dict] = []
    for s in sorted(brt_stops_raw, key=lambda x: x["stop_id"]):
        sid = s["stop_id"]
        name = s["name"].strip()
        lat = s.get("lat")
        lon = s.get("lon")
        has_coords = lat is not None and lon is not None
        entry = {
            "stop_id": sid,
            "name": name,
            "audio_slug": name_to_slug[name],
            "lat": round(float(lat), 7) if has_coords else None,
            "lon": round(float(lon), 7) if has_coords else None,
            "has_coords": has_coords,
            "in_route": sid in route_used_stop_ids,
        }
        stops_out.append(entry)
        stops_by_id[sid] = entry

    # Prepare output dirs
    routes_out_dir = args.out / "routes"
    routes_out_dir.mkdir(parents=True, exist_ok=True)
    # Remove stale route files before rewriting
    for stale in routes_out_dir.glob("*.json"):
        stale.unlink()

    # Build one JSON file per route + routes_index.json
    routes_index: list[dict] = []
    for r in sorted(brt_routes_raw, key=lambda x: x["route_id"]):
        rid = r["route_id"]
        file_name = f"{rid}.json"
        seq_out: list[dict] = []
        bbox_points: list[tuple[float, float]] = []

        for item in sorted(r.get("stop_sequence", []), key=lambda x: x["sequence"]):
            sid = item["stop_id"]
            st = stops_by_id.get(sid)
            if st is None:
                raise ValueError(f"Route {rid} references unknown stop_id {sid}")
            stop_name = st["name"]
            lat = st["lat"]
            lon = st["lon"]
            if lat is not None and lon is not None:
                bbox_points.append((lat, lon))
            seq_out.append({
                "seq": int(item["sequence"]),
                "stop_id": sid,
                "name": stop_name,
                "audio_slug": st["audio_slug"],
                "lat": lat,
                "lon": lon,
                "median_minutes_to_next": item.get("median_minutes_to_next"),
            })

        # Extract geometry as compact [lat, lon] pairs (note GeoJSON is [lon, lat])
        geom_raw = r.get("geometry")
        geometry_out: list[list[float]] = []
        if isinstance(geom_raw, dict) and geom_raw.get("type") == "LineString":
            for coord in geom_raw.get("coordinates", []):
                if isinstance(coord, list) and len(coord) >= 2:
                    lon_v, lat_v = float(coord[0]), float(coord[1])
                    geometry_out.append([round(lat_v, 6), round(lon_v, 6)])
                    bbox_points.append((lat_v, lon_v))

        bbox = compute_bbox(bbox_points)
        route_doc = {
            "route_id": rid,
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

        route_file = routes_out_dir / file_name
        with route_file.open("w", encoding="utf-8") as f:
            json.dump(route_doc, f, ensure_ascii=False, separators=(",", ":"))

        routes_index.append({
            "route_id": rid,
            "file": f"routes/{file_name}",
            "route_code": route_doc["route_code"],
            "headsign": route_doc["headsign"],
            "stop_count": len(seq_out),
            "bbox": bbox,
            "has_geometry": len(geometry_out) > 1,
            "stop_ids": [s["stop_id"] for s in seq_out],
        })

    # Write stops.json
    stops_out_path = args.out / "stops.json"
    with stops_out_path.open("w", encoding="utf-8") as f:
        json.dump(
            {
                "source": "https://github.com/notnamansinha/ahmedabad-transit-gtfs-pipeline",
                "license": "MIT (code/data) + ODbL (OpenStreetMap derived coordinates)",
                "agency": "brt",
                "stop_count": len(stops_out),
                "stops_with_coords": sum(1 for s in stops_out if s["has_coords"]),
                "stops": stops_out,
            },
            f,
            ensure_ascii=False,
            separators=(",", ":"),
        )

    # Write routes_index.json
    index_out_path = args.out / "routes_index.json"
    with index_out_path.open("w", encoding="utf-8") as f:
        json.dump(
            {
                "source": "https://github.com/notnamansinha/ahmedabad-transit-gtfs-pipeline",
                "agency": "brt",
                "route_count": len(routes_index),
                "routes": routes_index,
            },
            f,
            ensure_ascii=False,
            separators=(",", ":"),
        )

    used_slugs = sorted({s["audio_slug"] for s in stops_out if s["in_route"]})
    print(f"Converted {len(stops_out)} BRT stops ({sum(1 for s in stops_out if s['has_coords'])} with coords)")
    print(f"Converted {len(routes_index)} BRT routes -> {routes_out_dir}")
    print(f"Unique stop names used in routes: {len(used_slugs)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
