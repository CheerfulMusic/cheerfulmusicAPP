"""Release preflight, run as the Java service user with its encoder and staging path.

Creates one second of synthetic audio in a temporary staging subdirectory and
converts WAV -> MP3 -> WAV. No database, credentials, or customer files are read.
No tools are installed and no configuration or services are changed.
"""
import argparse
import hashlib
import json
import pathlib
import shutil
import subprocess
import tempfile
import wave


def check(ffmpeg, staging):
    executable = shutil.which(ffmpeg)
    if not executable:
        raise RuntimeError('FFmpeg executable not found or not executable by the service user')
    version = subprocess.check_output([executable, '-version'], stderr=subprocess.STDOUT,
                                      universal_newlines=True, timeout=10).splitlines()[0]
    # The application creates its own staging directory; check that ability too.
    staging.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='distribution-preflight-', dir=str(staging)) as temp:
        folder = pathlib.Path(temp)
        source, mp3, wav = folder / 'source.wav', folder / 'audio.mp3', folder / 'audio.wav'
        with wave.open(str(source), 'wb') as audio:
            audio.setparams((1, 2, 8000, 0, 'NONE', 'not compressed'))
            audio.writeframes(b'\0\0' * 8000)
        common = [executable, '-nostdin', '-hide_banner', '-v', 'error', '-xerror', '-y',
                  '-protocol_whitelist', 'file']
        for input_path, output_path, codec in [(source, mp3, ['-c:a', 'libmp3lame', '-b:a', '320k']),
                                               (mp3, wav, ['-c:a', 'pcm_s16le'])]:
            result = subprocess.run(common + ['-i', str(input_path), '-map', '0:a:0', '-vn',
                                    '-map_metadata', '-1', '-threads', '1'] + codec +
                                    ['-ar', '44100', '-ac', '2', str(output_path)],
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=40)
            if result.returncode:
                raise RuntimeError('FFmpeg cannot encode/decode the required MP3 and WAV formats')
        with wave.open(str(wav), 'rb') as audio:
            if (audio.getframerate(), audio.getnchannels(), audio.getsampwidth()) != (44100, 2, 2):
                raise RuntimeError('Unexpected WAV output: expected 44.1 kHz stereo PCM16')
            if not 44000 <= audio.getnframes() < 45000:
                raise RuntimeError('Incomplete WAV conversion')
        digest = hashlib.sha256()
        with open(executable, 'rb') as binary:
            for block in iter(lambda: binary.read(1024 * 1024), b''):
                digest.update(block)
        return {'status': 'PASS', 'ffmpeg': str(pathlib.Path(executable).resolve()),
                'sha256': digest.hexdigest(), 'version': version[:200],
                'wav': 'PCM16/44100Hz/stereo', 'mp3': 'libmp3lame/320k', 'stagingWritable': True}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--ffmpeg', default='ffmpeg')
    parser.add_argument('--staging', type=pathlib.Path, required=True)
    args = parser.parse_args()
    try:
        print(json.dumps(check(args.ffmpeg, args.staging)))
    except (OSError, RuntimeError, subprocess.SubprocessError, wave.Error) as error:
        # Do not echo provider/customer files or binary stderr into release logs.
        parser.exit(1, 'FAIL: audio conversion prerequisite check failed (' + type(error).__name__ + '). '
                    'Check the configured FFmpeg binary, service-user access, codecs and staging permissions.\n')
