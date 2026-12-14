import React, { useCallback, useEffect, useRef, useState } from 'react';
import type { HostStreamMode, RemoteActionPayload } from '../types/remotelink';

interface RemoteScreenViewportProps {
  stream: MediaStream | null;
  dataChannelReady: boolean;
  accessibilityEnabled: boolean;
  hostMode?: HostStreamMode;
  cctvFilter?: 'normal' | 'green' | 'thermal' | 'noir';
  onSendAction: (payload: RemoteActionPayload) => boolean;
}

interface RippleFeedback {
  id: number;
  xPercent: number;
  yPercent: number;
  kind: 'tap' | 'long_press' | 'swipe';
}

interface Point2D {
  x: number;
  y: number;
}

function clamp01(val: number): number {
  return Math.max(0, Math.min(1, val));
}

export function RemoteScreenViewport({
  stream,
  dataChannelReady,
  accessibilityEnabled,
  hostMode = 'screen',
  cctvFilter = 'normal',
  onSendAction,
}: RemoteScreenViewportProps) {
  const isCctv = hostMode === 'cctv';
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const [ripples, setRipples] = useState<RippleFeedback[]>([]);

  const pointerActiveRef = useRef(false);
  const pointerIdRef = useRef<number | null>(null);
  const startPointRef = useRef<Point2D | null>(null);
  const startTimeRef = useRef<number>(0);
  const pathPointsRef = useRef<Point2D[]>([]);
  const movedRef = useRef(false);
  const longPressTimerRef = useRef<number | null>(null);
  const longPressFiredRef = useRef(false);
  const lastWheelTsRef = useRef<number>(0);

  useEffect(() => {
    const videoEl = videoRef.current;
    if (!videoEl) return;
    if (videoEl.srcObject !== stream) {
      videoEl.srcObject = stream;
    }
  }, [stream]);

  const spawnRipple = useCallback(
    (nx: number, ny: number, kind: RippleFeedback['kind']) => {
      const id = Date.now() + Math.random();
      setRipples((prev) => [
        ...prev.slice(-4),
        { id, xPercent: nx * 100, yPercent: ny * 100, kind },
      ]);
      window.setTimeout(() => {
        setRipples((prev) => prev.filter((item) => item.id !== id));
      }, 360);
    },
    []
  );

  const getNormalizedCoords = useCallback(
    (clientX: number, clientY: number): { nx: number; ny: number; boxX: number; boxY: number } | null => {
      const video = videoRef.current;
      if (!video || video.videoWidth === 0 || video.videoHeight === 0) {
        return null;
      }
      const rect = video.getBoundingClientRect();
      if (rect.width <= 0 || rect.height <= 0) return null;

      const videoAspect = video.videoWidth / video.videoHeight;
      const boxAspect = rect.width / rect.height;

      let renderedWidth = rect.width;
      let renderedHeight = rect.height;
      let offsetX = 0;
      let offsetY = 0;

      if (boxAspect > videoAspect) {
        renderedHeight = rect.height;
        renderedWidth = rect.height * videoAspect;
        offsetX = (rect.width - renderedWidth) / 2;
      } else {
        renderedWidth = rect.width;
        renderedHeight = rect.width / videoAspect;
        offsetY = (rect.height - renderedHeight) / 2;
      }

      const relX = clientX - rect.left - offsetX;
      const relY = clientY - rect.top - offsetY;

      if (
        relX < 0 ||
        relX > renderedWidth ||
        relY < 0 ||
        relY > renderedHeight
      ) {
        return null;
      }

      const nx = clamp01(relX / renderedWidth);
      const ny = clamp01(relY / renderedHeight);
      const boxX = (clientX - rect.left) / rect.width;
      const boxY = (clientY - rect.top) / rect.height;
      return { nx, ny, boxX, boxY };
    },
    []
  );

  const clearLongPressTimer = () => {
    if (longPressTimerRef.current !== null) {
      window.clearTimeout(longPressTimerRef.current);
      longPressTimerRef.current = null;
    }
  };

  const handlePointerDown = (e: React.PointerEvent<HTMLVideoElement>) => {
    if (isCctv) return;
    if (e.button !== 0 && e.pointerType === 'mouse') return;
    const coords = getNormalizedCoords(e.clientX, e.clientY);
    if (!coords) return;

    e.currentTarget.setPointerCapture(e.pointerId);
    pointerActiveRef.current = true;
    pointerIdRef.current = e.pointerId;
    startPointRef.current = { x: coords.nx, y: coords.ny };
    startTimeRef.current = performance.now();
    pathPointsRef.current = [{ x: coords.nx, y: coords.ny }];
    movedRef.current = false;
    longPressFiredRef.current = false;

    clearLongPressTimer();
    longPressTimerRef.current = window.setTimeout(() => {
      if (pointerActiveRef.current && !movedRef.current && startPointRef.current) {
        longPressFiredRef.current = true;
        onSendAction({
          type: 'long_press',
          x: startPointRef.current.x,
          y: startPointRef.current.y,
          durationMs: 600,
        });
        spawnRipple(coords.boxX, coords.boxY, 'long_press');
      }
    }, 520);
  };

  const handlePointerMove = (e: React.PointerEvent<HTMLVideoElement>) => {
    if (isCctv || !pointerActiveRef.current || pointerIdRef.current !== e.pointerId) return;
    const coords = getNormalizedCoords(e.clientX, e.clientY);
    if (!coords || !startPointRef.current) return;

    const dx = coords.nx - startPointRef.current.x;
    const dy = coords.ny - startPointRef.current.y;
    const dist = Math.hypot(dx, dy);

    if (dist > 0.015) {
      movedRef.current = true;
      clearLongPressTimer();
    }

    const prev = pathPointsRef.current[pathPointsRef.current.length - 1];
    if (!prev || Math.hypot(coords.nx - prev.x, coords.ny - prev.y) > 0.01) {
      pathPointsRef.current.push({ x: coords.nx, y: coords.ny });
    }
  };

  const finishPointer = (e: React.PointerEvent<HTMLVideoElement>) => {
    if (isCctv || !pointerActiveRef.current || pointerIdRef.current !== e.pointerId) return;
    clearLongPressTimer();
    pointerActiveRef.current = false;
    pointerIdRef.current = null;

    try {
      e.currentTarget.releasePointerCapture(e.pointerId);
    } catch {
      // ignore if capture already released
    }

    const coords = getNormalizedCoords(e.clientX, e.clientY);
    const startPt = startPointRef.current;
    if (!startPt) return;

    const elapsedMs = Math.max(40, Math.round(performance.now() - startTimeRef.current));

    if (longPressFiredRef.current) {
      return;
    }

    if (movedRef.current) {
      const points = pathPointsRef.current;
      if (coords) {
        points.push({ x: coords.nx, y: coords.ny });
      }
      // Downsample path cleanly to <= 20 points for Android GestureDescription
      const sampled =
        points.length <= 20
          ? points
          : points.filter((_, idx) => idx === 0 || idx === points.length - 1 || idx % Math.ceil(points.length / 18) === 0);

      onSendAction({
        type: 'swipe',
        points: sampled,
        durationMs: Math.min(1500, Math.max(80, elapsedMs)),
      });
      if (coords) {
        spawnRipple(coords.boxX, coords.boxY, 'swipe');
      }
    } else {
      onSendAction({
        type: 'tap',
        x: startPt.x,
        y: startPt.y,
      });
      if (coords) {
        spawnRipple(coords.boxX, coords.boxY, 'tap');
      }
    }
  };

  const handleWheel = (e: React.WheelEvent<HTMLVideoElement>) => {
    if (isCctv) return;
    const now = performance.now();
    if (now - lastWheelTsRef.current < 120) return;
    const coords = getNormalizedCoords(e.clientX, e.clientY);
    if (!coords) return;

    lastWheelTsRef.current = now;
    onSendAction({
      type: 'scroll',
      x: coords.nx,
      y: coords.ny,
      direction: e.deltaY > 0 ? 'down' : 'up',
      distanceRatio: 0.25,
    });
  };

  return (
    <div className="relative flex-1 w-full h-full bg-slate-950 flex items-center justify-center overflow-hidden select-none">
      {!stream && (
        <div className="text-center px-6 py-8">
          <p className="text-sm font-medium text-slate-200">
            {isCctv
              ? 'Waiting for live CCTV camera stream...'
              : 'Waiting for video frames from Android MediaProjection...'}
          </p>
          <p className="mt-1 text-xs text-slate-400">
            {isCctv
              ? 'Approve the viewer request on the camera phone if prompted.'
              : 'Accept the screen-capture prompt on the host phone if it has not been granted yet.'}
          </p>
        </div>
      )}

      <div className="relative w-full h-full flex items-center justify-center">
        <video
          ref={videoRef}
          autoPlay
          playsInline
          muted
          onPointerDown={handlePointerDown}
          onPointerMove={handlePointerMove}
          onPointerUp={finishPointer}
          onPointerCancel={finishPointer}
          onWheel={handleWheel}
          className={`w-full h-full object-contain touch-none ${
            isCctv ? 'cursor-default' : dataChannelReady ? 'cursor-crosshair' : 'cursor-wait'
          } ${
            cctvFilter === 'green'
              ? 'contrast-150 brightness-90 hue-rotate-[70deg]'
              : cctvFilter === 'thermal'
                ? 'grayscale contrast-200 invert'
                : cctvFilter === 'noir'
                  ? 'grayscale contrast-125'
                  : ''
          }`}
        />

        {ripples.map((ripple) => (
          <span
            key={ripple.id}
            style={{
              left: `${ripple.xPercent}%`,
              top: `${ripple.yPercent}%`,
            }}
            className={`pointer-events-none absolute -translate-x-1/2 -translate-y-1/2 rounded-full border-2 ${
              ripple.kind === 'long_press'
                ? 'w-10 h-10 border-amber-400 bg-amber-400/20'
                : ripple.kind === 'swipe'
                  ? 'w-7 h-7 border-sky-400 bg-sky-400/20'
                  : 'w-6 h-6 border-emerald-400 bg-emerald-400/25'
            }`}
          />
        ))}
      </div>

      {!isCctv && !accessibilityEnabled && stream && (
        <div className="absolute bottom-3 left-1/2 -translate-x-1/2 bg-amber-950/90 border border-amber-700 text-amber-100 px-3 py-1.5 rounded-md text-xs">
          View-only: RemoteLink Accessibility Service is not enabled on the host phone.
        </div>
      )}
    </div>
  );
}
