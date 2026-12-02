CREATE TABLE IF NOT EXISTS pedidos (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    mesa_id BIGINT NOT NULL,
    mesa_numero INT NOT NULL DEFAULT 0,
    mesero_id BIGINT NOT NULL,
    mesero_nombre VARCHAR(100) NOT NULL DEFAULT '',
    estado VARCHAR(10) NOT NULL DEFAULT 'ABIERTO'
        CHECK (estado IN ('ABIERTO','EN_COCINA','LISTO','ENTREGADO','PAGADO','CANCELADO')),
    fecha_apertura TIMESTAMPTZ NOT NULL DEFAULT now(),
    fecha_envio TIMESTAMPTZ,
    fecha_cierre TIMESTAMPTZ
);

CREATE TABLE IF NOT EXISTS detalle_pedido (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    pedido_id BIGINT NOT NULL REFERENCES pedidos(id) ON DELETE CASCADE,
    producto_id BIGINT NOT NULL,
    nombre VARCHAR(100) NOT NULL,
    cantidad INT NOT NULL CHECK (cantidad > 0),
    precio_unitario NUMERIC(10,2) NOT NULL,
    nota VARCHAR(200)
);

CREATE TABLE IF NOT EXISTS pagos (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    pedido_id BIGINT NOT NULL UNIQUE REFERENCES pedidos(id),
    metodo VARCHAR(15) NOT NULL CHECK (metodo IN ('EFECTIVO','TARJETA','TRANSFERENCIA')),
    subtotal NUMERIC(12,2) NOT NULL,
    impuesto NUMERIC(12,2) NOT NULL,
    propina NUMERIC(12,2) NOT NULL DEFAULT 0,
    total NUMERIC(12,2) NOT NULL,
    fecha TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_pedidos_cocina ON pedidos (estado, fecha_envio);
CREATE INDEX IF NOT EXISTS idx_pagos_fecha ON pagos (fecha);
CREATE INDEX IF NOT EXISTS idx_detalle_pedido ON detalle_pedido (pedido_id);

-- Un solo pedido activo por mesa en la BD de pedidos
CREATE UNIQUE INDEX IF NOT EXISTS uq_pedido_mesa_activo ON pedidos (mesa_id)
    WHERE estado IN ('ABIERTO','EN_COCINA','LISTO','ENTREGADO');
