#!/usr/bin/env python3
"""Generate network-free parser fixtures from controlled values, never raw captures.

Protocol field names and numeric regression constraints are retained. IDs are inert
parser inputs, not evidence of fetching the corresponding public content.
"""
import copy
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1] / 'app/src/test/resources/fixtures'


def write(platform, name, value):
    path = ROOT / platform / name
    data = json.dumps(value, ensure_ascii=False, separators=(',', ':'))
    if name.endswith('.html'):
        data = '<script type="application/json" data-sjs>' + data + '</script>'
    path.write_text(data + '\n')


def envelope(data):
    return {'require': [['ScheduledServerJS', 'handle', {'__bbox': {'result': {'data': data}}}]]}


def mpd(platform, count):
    host = 'cdn.example.test' if platform == 'instagram' else 'video.example.net'
    video = []
    for i in range(count):
        width, height, rate, fps = (718, 1276, 59907, '30') if platform == 'instagram' else (1080, 1080, 1872083, '2997/100')
        video.append(f'<Representation id="fixture-video-{i}" mimeType="video/mp4" codecs="vp09.00.40.08" width="{width}" height="{height}" bandwidth="{rate + i}" frameRate="{fps}"><BaseURL>https://{host}/dash-{i}.mp4?oe=7FFFFFFF</BaseURL></Representation>')
    audio = f'<AdaptationSet mimeType="audio/mp4" codecs="mp4a.40.2"><Representation id="fixture-audio" bandwidth="128000"><BaseURL>https://{host}/audio.m4a?oe=7FFFFFFF</BaseURL></Representation></AdaptationSet>'
    return '<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><Period><AdaptationSet>' + ''.join(video) + '</AdaptationSet>' + audio + '</Period></MPD>'


def image(index=1):
    return {'media_type': 1, 'image_versions2': {'candidates': [{'url': f'https://cdn.example.test/media-{index}.jpg?oe=7FFFFFFF'}, {'url': f'https://cdn.example.test/media-{index}-small.jpg?oe=7FFFFFFF'}]}}


def instagram():
    reel = {'code': 'DeTUk4sDSp-', 'pk': '4004634989362489982', '__typename': 'XIGPolarisVideoMedia', 'media_type': 2,
            'caption': {'text': 'SYNTHETIC: an example clip for parser testing.'}, 'user': {'username': 'fixture_creator'},
            'video_duration': 43.766666, 'display_uri': 'https://cdn.example.test/image.jpg?oe=7FFFFFFF',
            'video_versions': [{'type': 101 + i, 'url': f'https://cdn.example.test/video-{i}.mp4?oe=7FFFFFFF'} for i in range(3)],
            'video_dash_manifest': mpd('instagram', 6)}
    post = dict(image(), code='DeJ28eTxo4s', pk='4001971394119634476', caption={'text': 'SYNTHETIC: an example image.'}, user={'username': 'fixture_image_creator'})
    for name, media in [('reel', reel), ('post', post)]:
        write('instagram', name + '.html', envelope({'xig_polaris_media': {'if_not_gated_logged_out': media}}))
    for name, code, types in [('post-single-image', 'PostImage01', [1]), ('post-carousel-images', 'PostImages1', [1, 1]), ('post-carousel-mixed', 'PostMixed01', [1, 1, 2, 2, 1, 1, 1])]:
        items = []
        for i, kind in enumerate(types):
            item = image(i + 1)
            if kind == 2:
                item.update(media_type=2, video_versions=[{'url': f'https://cdn.example.test/video-{i}.mp4'}])
            items.append(item)
        media = dict(code=code, taken_at=1700000000, caption={'text': 'A public science update with useful details for readers.'}, user={'username': 'public_science'})
        if len(items) == 1:
            media.update(items[0])
        else:
            media.update(media_type=8, carousel_media=items)
        write('instagram', name + '.html', envelope({'xig_polaris_media': {'if_not_gated_logged_out': media}}))


def facebook():
    target = {'id': '10155529876156509', '__typename': 'Video', 'owner': {'name': 'Fixture Publisher'}, 'height': 1080, 'width': 1080,
              'length_in_second': 44.181, 'thumbnailImage': {'uri': 'https://video.example.net/media-1.jpg?oe=7FFFFFFF'},
              'videoDeliveryLegacyFields': {'browser_native_hd_url': 'https://video.example.net/hd.mp4?oe=7FFFFFFF', 'browser_native_sd_url': 'https://video.example.net/sd.mp4?oe=7FFFFFFF', 'dash_manifest_url': 'https://video.example.net/fixture.mpd?oe=7FFFFFFF', 'dash_manifest_xml_string': mpd('facebook', 4)}}
    write('facebook', 'public-reel.html', envelope({'fragments': [{'id': target['id']}, target]}))
    other = copy.deepcopy(target); other['id'] = '999999999999999'
    other = json.loads(json.dumps(other).replace('video.example.net', 'related.example.net'))
    write('facebook', 'multiple-videos.html', {'data': {'up_next': [other], 'fragments': [target]}})
    photo = {'__typename': 'Photo', 'id': '111222333', 'photo_image': {'uri': 'https://scontent.example.fbcdn.net/photo-1.jpg', 'width': 810, 'height': 540}}
    story = {'__typename': 'Story', 'post_id': '123456789', 'creation_time': 1700000000, 'actors': [{'name': 'Public Science'}], 'message': {'text': 'A public science update with useful details for readers.'}, 'attachments': [{'styles': {'attachment': {'media': photo}}}]}
    write('facebook', 'post-single-photo.html', envelope({'node_v2': story}))
    write('facebook', 'photo-page.html', envelope({'currMedia': {'__typename': 'Photo', 'id': '987654321', 'created_time': 1700000000, 'image': {'uri': 'https://scontent.example.fbcdn.net/photo-1.jpg', 'width': 1200, 'height': 800}, 'creation_story': {'post_id': '123456789', 'message': story['message'], 'actors': story['actors']}}}))


def youtube():
    for name, count, progressive, expiry in [('visionos-synthetic-player.json', 16, False, 1792358153), ('android-vr-synthetic-player.json', 10, True, 1792358157)]:
        formats = []
        for i in range(count):
            formats.append({'itag': 100 + i, 'mimeType': 'video/mp4; codecs="avc1.42001E"' if i < count - 1 else 'audio/mp4; codecs="mp4a.40.2"', 'bitrate': 100000 + i * 1000, 'width': 640, 'height': 360, 'fps': 30, 'url': f'https://rr1---sn-placeholder.googlevideo.com/videoplayback?expire={expiry}&itag={100 + i}'})
        data = {'adaptiveFormats': formats, 'serverAbrStreamingUrl': f'https://rr1---sn-placeholder.googlevideo.com/sabr?expire={expiry}'}
        if progressive:
            data['formats'] = [{'itag': 18, 'mimeType': 'video/mp4; codecs="avc1.42001E, mp4a.40.2"', 'width': 640, 'height': 360, 'url': f'https://rr1---sn-placeholder.googlevideo.com/videoplayback?expire={expiry}&itag=18'}]
        else:
            data['hlsManifestUrl'] = f'https://rr1---sn-placeholder.googlevideo.com/index.m3u8?expire={expiry}'
        write('youtube', name, {'playabilityStatus': {'status': 'OK'}, 'videoDetails': {'videoId': 'jNQXAC9IVRw', 'title': 'SYNTHETIC parser clip', 'author': 'Fixture Creator', 'lengthSeconds': '19', 'thumbnail': {'thumbnails': [{'url': 'https://images.example.test/fixture.jpg'}]}}, 'streamingData': data})
    write('youtube', 'synthetic-bot-check.json', {'playabilityStatus': {'status': 'LOGIN_REQUIRED', 'reason': 'Sign in to confirm you’re not a bot'}})


if __name__ == '__main__':
    instagram(); facebook(); youtube()
