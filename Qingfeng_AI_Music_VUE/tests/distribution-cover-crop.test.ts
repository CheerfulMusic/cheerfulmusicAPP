import { describe, expect, it } from 'vitest'
import { releaseCoverCrop } from '../src/modules/distribution/cover-crop'

describe('release artwork crop', () => {
  it('keeps the selected region inside the original image', () => {
    expect(releaseCoverCrop(4000, 3000, 1, 1, 0)).toEqual({ x: 1000, y: 0, size: 3000 })
    expect(releaseCoverCrop(3000, 4000, 1, 0.5, 0.5)).toEqual({ x: 0, y: 500, size: 3000 })
  })
  it('limits zoom so valid originals never need upscaling', () => {
    expect(releaseCoverCrop(6000, 4000, 10, 1, 1)).toEqual({ x: 3000, y: 1000, size: 3000 })
    expect(releaseCoverCrop(1024, 800, 2, 1, 1)).toEqual({ x: 224, y: 0, size: 800 })
  })
})
