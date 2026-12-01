// Compare the central clothing region using a coarse RGB grid. The wardrobe
// photo stays in the browser. Only catalog pages and product images are fetched.
async function wardrobePhotoSignature(url) {
  const img = new Image();
  img.src = url;
  await img.decode();
  const canvas = document.createElement('canvas');
  canvas.width = canvas.height = 12;
  const ctx = canvas.getContext('2d', {willReadFrequently: true});
  ctx.fillStyle = '#fff';
  ctx.fillRect(0, 0, 12, 12);
  ctx.drawImage(img, img.width * .2, img.height * .15, img.width * .6, img.height * .7, 0, 0, 12, 12);
  return ctx.getImageData(0, 0, 12, 12).data;
}

async function rankWardrobePhoto(photo, categories, isCurrent) {
  const target = await wardrobePhotoSignature(photo.image);
  const candidates = [];
  const seen = new Set();
  let pageNo = 1;
  let pages;
  do {
    const params = {pageNo, pageSize: 48};
    if (categories.includes(photo.category)) params.category = photo.category;
    const result = await axios.get('/search/list', {params});
    pages = result.pages || 1;
    const items = (result.list || []).filter(it => categories.includes(it.category) &&
      it.status === 1 && it.stock > 0 && it.image && !seen.has(it.id));
    for (let offset = 0; offset < items.length && isCurrent(); offset += 6) {
      await Promise.all(items.slice(offset, offset + 6).map(async it => {
        seen.add(it.id);
        const url = new URL(it.image, location.href);
        if (url.origin !== location.origin) return;
        try {
          const pixels = await wardrobePhotoSignature(url.href);
          let difference = 0;
          for (let i = 0; i < pixels.length; i++) difference += Math.abs(target[i] - pixels[i]);
          candidates.push({...it, itemId: it.id, difference});
        } catch {
          // Historical product records may reference an image that no longer exists.
        }
      }));
    }
    pageNo++;
  } while (pageNo <= pages && isCurrent());
  return candidates.sort((a, b) => a.difference - b.difference || a.id - b.id).slice(0, 8);
}
