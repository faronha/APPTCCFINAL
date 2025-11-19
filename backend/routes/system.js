const express = require('express');
const router = express.Router();
const { authenticateToken } = require('../middleware/auth');
const SystemController = require('../controllers/systemController');

// Todas as rotas requerem autenticação
router.use(authenticateToken);

// Obter métricas do sistema
router.get('/metrics', SystemController.getMetrics);

// Otimizar sistema
router.post('/optimize', SystemController.optimize);

// Obter histórico de otimizações
router.get('/history', SystemController.getHistory);

module.exports = router;

