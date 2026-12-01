ARG NGINX_IMAGE=nginx:1.28.0-alpine
FROM ${NGINX_IMAGE}
COPY zmall-nginx/html/zmall-portal /usr/share/nginx/html/zmall-portal
COPY zmall-nginx/html/zmall-admin /usr/share/nginx/html/zmall-admin
COPY zmall-nginx/html/zm-refresh-admin /usr/share/nginx/html/zm-refresh-admin
COPY zmall-nginx/html/shared /usr/share/nginx/html/shared
COPY deploy/demo/images /usr/share/nginx/demo-catalog
COPY deploy/nginx/default.conf.template /etc/nginx/templates/default.conf.template
COPY deploy/nginx/proxy.conf /etc/nginx/zmall-proxy.conf
