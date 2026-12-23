#!/usr/bin/env bash
# Đưa trang giới thiệu site/ lên Cloudflare (miễn phí). Cần đăng nhập trước: npx wrangler login
set -e
cd "$(dirname "$0")/.."
PROJECT="${1:-cafeflow}"

mkdir -p site/docs
cp BaoCao_LapTrinhMang_CafeFlow.docx site/docs/BaoCao_CafeFlow.docx
cp "CaféFlow_ThuyetTrinh_DoAn.pptx" site/docs/ThuyetTrinh_DoAn_CafeFlow.pptx
cp "caféflow-trình-bày-sản-phẩm-ứng-dụng-thực-tế.pptx" site/docs/TrinhBay_SanPham_CafeFlow.pptx
cp MO_HINH_TONG_THE_CAFEFLOW.pdf site/docs/MoHinh_TongThe_CafeFlow.pdf
cp MO_HINH_TONG_THE_CAFEFLOW.html site/mo-hinh.html

WORK="$(mktemp -d -t cafeflow-site)"
trap 'rm -rf "$WORK"' EXIT
cp -R site "$WORK/public"
cat > "$WORK/wrangler.jsonc" <<JSON
{
  "name": "$PROJECT",
  "compatibility_date": "2026-12-17",
  "assets": { "directory": "public" }
}
JSON
cd "$WORK" && npx -y wrangler@4 deploy
