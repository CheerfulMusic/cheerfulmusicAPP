export interface CoverCrop { x: number; y: number; size: number }
export const releaseCoverSide = 3000
export function releaseCoverCrop(width: number, height: number, zoom: number, x: number, y: number): CoverCrop {
  const side = Math.min(width, height)
  const boundedZoom = Math.max(1, Math.min(zoom, Math.max(1, side / releaseCoverSide)))
  const size = Math.floor(side / boundedZoom)
  const clamp = (value: number) => Math.max(0, Math.min(1, value))
  return { size, x: Math.round((width - size) * clamp(x)), y: Math.round((height - size) * clamp(y)) }
}
