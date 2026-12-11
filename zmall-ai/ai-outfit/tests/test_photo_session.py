import base64
import io
import unittest
from unittest.mock import AsyncMock, Mock, patch

from PIL import Image

from app.services.photo_session import (
    PHOTO_SESSION_TTL, PhotoSessionConflict, PhotoSessionService,
    normalize_photo, owned_photo_key,
)


def photo_uri():
    buffer = io.BytesIO()
    Image.new('RGB', (4, 4), 'gray').save(buffer, format='PNG')
    return 'data:image/png;base64,' + base64.b64encode(buffer.getvalue()).decode('ascii')


class PhotoSessionTest(unittest.IsolatedAsyncioTestCase):
    async def test_api_requires_explicit_consent_before_accessing_redis(self):
        from fastapi import HTTPException
        from pydantic import ValidationError
        from app.api.outfit_product import PhotoUploadRequest, upload_photo

        request = Mock()
        request.state.user_id = 20
        redis = AsyncMock()
        redis.get.return_value = None
        redis.eval.return_value = 1
        with patch('app.api.outfit_product.get_redis', new=AsyncMock(return_value=redis)) as connect:
            for fields in ({}, {'consent': False}):
                with self.assertRaises(HTTPException) as error:
                    await upload_photo(PhotoUploadRequest(photo=photo_uri(), **fields), request)
                self.assertEqual(error.exception.status_code, 400)
            for invalid in (1, 'true', None):
                with self.assertRaises(ValidationError):
                    PhotoUploadRequest(photo=photo_uri(), consent=invalid)
            connect.assert_not_awaited()
            result = await upload_photo(PhotoUploadRequest(photo=photo_uri(), consent=True), request)
            self.assertTrue(result.photoSessionKey.startswith('20:'))
            redis.eval.assert_awaited_once()

    def test_canonical_owner_and_encoded_image(self):
        token = 'abc12345' * 4
        self.assertEqual(owned_photo_key(20, '20:' + token), 'ai:photo:session:v2:20:' + token)
        self.assertIsNone(owned_photo_key(20, '21:' + token))
        self.assertIsNone(owned_photo_key(20, '020:' + token))
        self.assertIsNone(owned_photo_key(20, '20:invalid'))
        self.assertEqual(normalize_photo(photo_uri()), photo_uri().split(',')[1])
        with self.assertRaises(ValueError):
            normalize_photo('data:image/jpeg;base64,not-base64!')
        with self.assertRaises(ValueError):
            normalize_photo(photo_uri().replace('image/png', 'image/jpeg'))

    async def test_upload_uses_private_redis_ttl_and_generation_fence(self):
        redis = AsyncMock()
        redis.get.return_value = 'generation'
        redis.eval.return_value = 1
        session = await PhotoSessionService(redis).upload_photo(20, photo_uri())
        self.assertTrue(session.startswith('20:'))
        args = redis.eval.await_args.args
        self.assertEqual(args[2:6], ('account:erased:20', 'ai:photo:generation:20', 'ai:photo:index:20', owned_photo_key(20, session)))
        self.assertEqual(args[6], 'generation')
        self.assertEqual(args[-2], PHOTO_SESSION_TTL)
        redis.eval.return_value = -2
        with self.assertRaises(PhotoSessionConflict):
            await PhotoSessionService(redis).upload_photo(20, photo_uri())
        redis.eval.return_value = -1
        with self.assertRaises(PhotoSessionConflict):
            await PhotoSessionService(redis).upload_photo(20, photo_uri())

    async def test_clear_legacy_scope_and_retry(self):
        redis = AsyncMock()
        async def keys(match, count):
            yield match[:-1] + '0123456789ab'
        redis.scan_iter = Mock(side_effect=keys)
        service = PhotoSessionService(redis)
        for _ in range(2):
            await service.clear_photo(20)
        self.assertEqual(redis.eval.await_count, 2)
        self.assertEqual(redis.eval.await_args.args[-1], 'ai:photo:session:v2:20:')
        self.assertEqual([c.kwargs['match'] for c in redis.scan_iter.call_args_list], [
            'ai:photo:session:20:*', 'ai:photo:session:url:20:*',
            'ai:photo:session:20:*', 'ai:photo:session:url:20:*',
        ])
        self.assertEqual(redis.delete.await_count, 8)

    async def test_missing_owner_session_does_not_read_storage(self):
        redis = AsyncMock()
        self.assertIsNone(await PhotoSessionService(redis).get_photo(20, None))
        redis.eval.assert_not_awaited()


if __name__ == '__main__':
    unittest.main()
