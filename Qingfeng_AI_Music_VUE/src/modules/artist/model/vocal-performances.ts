import type { DiscoverShelfTrack } from './discover-shelves'
import rainCover from '../../../assets/discover/vocal-performances/hu-ran-xia-qi-yu.webp'
import poetCover from '../../../assets/discover/vocal-performances/liu-lang-shi-ren.webp'
import tomorrowCover from '../../../assets/discover/vocal-performances/ming-tian-zai-shuo.webp'
import walkedFarCover from '../../../assets/discover/vocal-performances/zou-le-na-me-yuan.webp'

const media = '/media/recommendations'
// These recordings have their own versions and do not reuse the AI sample IDs or lyric timelines.
const performances = [
  { id: 'hu-ran-xia-qi-yu', title: '忽然下起雨', stageName: '是二哈ya', audioHash: 'b6f3f97e3182', cover: rainCover, durationSeconds: 157.14 },
  { id: 'liu-lang-shi-ren', title: '流浪诗人', stageName: '吴大文Daven Wu', audioHash: '58376af9823c', cover: poetCover, durationSeconds: 203.81 },
  { id: 'ming-tian-zai-shuo', title: '明天再说', stageName: '马超', audioHash: '5fb7dd7a316d', cover: tomorrowCover, durationSeconds: 193.22 },
  { id: 'zou-le-na-me-yuan', title: '走了那么远', stageName: '茹蔚', audioHash: '5ecdb2d00d7a', cover: walkedFarCover, durationSeconds: 171.69 },
]

export const vocalPerformanceRows: DiscoverShelfTrack[] = performances.map(({ id, title, stageName, audioHash, cover, durationSeconds }) => {
  const trackId = `vocal-${id}`
  return {
    track: {
      id: trackId,
      title,
      audio: `${media}/${trackId}-${audioHash}-preview-128.mp3`,
      cover,
      provenance: 'IMPORTED',
    },
    stageName,
    durationSeconds,
  }
})
