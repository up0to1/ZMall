const { startServer } = require('./server.cjs');

// Keep the server in the runner process so shutdown never needs taskkill on Windows.
module.exports = async () => startServer();
