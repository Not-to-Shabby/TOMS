import { useState } from 'react';
import Map, { Layer, Marker, NavigationControl, Source } from 'react-map-gl/maplibre';
import type { MapMouseEvent, ViewState } from 'react-map-gl/maplibre';
import maplibregl from 'maplibre-gl';
import 'maplibre-gl/dist/maplibre-gl.css';
import { circleRing, insertionIndex, type DraftPoint, type LonLat } from '../../lib/routeDraft';

export type View = Pick<ViewState, 'longitude' | 'latitude' | 'zoom'>;

interface Props {
  view: View;
  onView: (v: View) => void;
  points: DraftPoint[];
  color: string;
  /** The road-snapped line, or null to draw straight lines. */
  line: LonLat[] | null;
  others: { id: number; color: string; line: LonLat[] }[];
  selectedKey: string | null;
  /** True while a click on the map places something. */
  placing: boolean;
  pending: { lat: number; lon: number } | null;
  onPlace: (lat: number, lon: number, index: number) => void;
  onSelect: (key: string) => void;
  onMove: (key: string, lat: number, lon: number) => void;
  /** The line was pulled at a spot between two points. */
  onBend: (index: number, lat: number, lon: number) => void;
}

const HIT = 'route-line-hitbox';
const lineString = (coordinates: LonLat[]) => ({ type: 'Feature' as const, properties: {}, geometry: { type: 'LineString' as const, coordinates } });

export default function RouteMap({ view, onView, points, color, line, others, selectedKey, placing, pending, onPlace, onSelect, onMove, onBend }: Props) {
  const [handle, setHandle] = useState<{ lat: number; lon: number; index: number; dragging: boolean } | null>(null);
  const drawn = line ?? points.map((p): LonLat => [p.lon, p.lat]);
  const stops = points.filter((p) => p.kind === 'stop');
  const onLine = (e: MapMouseEvent) => !!e.features?.some((f) => f.layer.id === HIT);

  const hover = (e: MapMouseEvent) => {
    if (handle?.dragging) return;
    const { lat, lng } = e.lngLat;
    setHandle(!placing && points.length > 1 && onLine(e) ? { lat, lon: lng, index: insertionIndex(points, line, lat, lng), dragging: false } : null);
  };
  const click = (e: MapMouseEvent) => {
    if (!placing) return;
    const { lat, lng } = e.lngLat;
    // On the line it goes between its neighbours; anywhere else it becomes the new end of the path.
    onPlace(lat, lng, onLine(e) ? insertionIndex(points, line, lat, lng) : points.length);
  };

  const radii = {
    type: 'FeatureCollection' as const,
    features: stops.map((s) => ({
      type: 'Feature' as const,
      properties: { selected: s.key === selectedKey },
      geometry: { type: 'Polygon' as const, coordinates: [circleRing(s.lat, s.lon, s.radius_m)] },
    })),
  };

  return (
    <Map
      {...view}
      mapLib={maplibregl}
      onMove={(e) => onView({ longitude: e.viewState.longitude, latitude: e.viewState.latitude, zoom: e.viewState.zoom })}
      onClick={click}
      onMouseMove={hover}
      mapStyle="https://basemaps.cartocdn.com/gl/dark-matter-gl-style/style.json"
      interactiveLayerIds={drawn.length > 1 ? [HIT] : []}
      cursor={placing ? 'crosshair' : handle ? 'pointer' : 'grab'}
    >
      <NavigationControl position="top-right" showCompass={false} />

      <Source id="stop-radii" type="geojson" data={radii}>
        <Layer id="stop-radii-fill" type="fill" paint={{ 'fill-color': '#ededed', 'fill-opacity': ['case', ['get', 'selected'], 0.18, 0.07] }} />
        <Layer id="stop-radii-edge" type="line" paint={{ 'line-color': '#ededed', 'line-width': 1, 'line-opacity': ['case', ['get', 'selected'], 0.9, 0.4] }} />
      </Source>

      {others.map((o) => (
        <Source key={o.id} id={`other-${o.id}`} type="geojson" data={lineString(o.line)}>
          <Layer id={`other-line-${o.id}`} type="line" paint={{ 'line-color': o.color, 'line-width': 3, 'line-opacity': 0.4, 'line-dasharray': [2, 2] }} />
        </Source>
      ))}

      {drawn.length > 1 && (
        <Source id="route-active" type="geojson" data={lineString(drawn)}>
          <Layer id={HIT} type="line" paint={{ 'line-color': '#000', 'line-opacity': 0, 'line-width': 20 }} />
          <Layer id="route-line-active" type="line" paint={{ 'line-color': color, 'line-width': 4 }} />
        </Source>
      )}

      {handle?.dragging && (
        <Source
          id="bend-preview"
          type="geojson"
          data={lineString([points[handle.index - 1], handle, points[handle.index]].filter(Boolean).map((p): LonLat => [p.lon, p.lat]))}
        >
          <Layer id="bend-preview-line" type="line" paint={{ 'line-color': '#ededed', 'line-width': 2, 'line-dasharray': [2, 2] }} />
        </Source>
      )}
      {handle && (
        <Marker
          longitude={handle.lon}
          latitude={handle.lat}
          draggable
          onDragStart={() => setHandle({ ...handle, dragging: true })}
          onDrag={(e) => setHandle({ ...handle, lat: e.lngLat.lat, lon: e.lngLat.lng, dragging: true })}
          onDragEnd={(e) => {
            setHandle(null);
            onBend(handle.index, e.lngLat.lat, e.lngLat.lng);
          }}
        >
          <div title="Drag to bend the line" style={{ width: 12, height: 12, borderRadius: 6, background: 'var(--bg-dark)', border: '2px solid var(--accent)', cursor: 'grab' }} />
        </Marker>
      )}

      {points.map((p) => {
        const number = p.kind === 'stop' ? stops.indexOf(p) + 1 : null;
        const on = p.key === selectedKey;
        return (
          <Marker
            key={p.key}
            longitude={p.lon}
            latitude={p.lat}
            draggable
            style={{ zIndex: on ? 2 : number === null ? 0 : 1 }}
            onClick={(e) => {
              // Otherwise the map takes the click as well and places another point here.
              e.originalEvent.stopPropagation();
              onSelect(p.key);
            }}
            onDragEnd={(e) => onMove(p.key, e.lngLat.lat, e.lngLat.lng)}
          >
            <button
              type="button"
              aria-label={number === null ? 'Shaping point' : `Stop ${number}, ${p.name || 'no name'}`}
              aria-pressed={on}
              className="num"
              style={{
                display: 'grid', placeItems: 'center', padding: 0, cursor: 'pointer', font: 'inherit', fontSize: 12, fontWeight: 600,
                width: number === null ? 12 : 24, height: number === null ? 12 : 24, borderRadius: 12,
                background: on ? 'var(--accent)' : 'var(--bg-card)',
                color: on ? 'var(--bg-dark)' : 'var(--text-primary)',
                border: `2px solid ${on ? 'var(--bg-dark)' : number === null ? 'var(--text-secondary)' : 'var(--accent)'}`,
              }}
            >
              {number}
            </button>
          </Marker>
        );
      })}

      {pending && (
        <Marker longitude={pending.lon} latitude={pending.lat}>
          <div aria-label="New stop" role="img" style={{ width: 24, height: 24, borderRadius: 12, border: '2px dashed var(--accent)', background: 'var(--bg-dark)' }} />
        </Marker>
      )}
    </Map>
  );
}
