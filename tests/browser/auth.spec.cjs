const { test, expect, noOverflow } = require('./fixtures.cjs');

for (const name of ['login', 'register']) {
  test(name + ' keeps the account switch inside the card with validation errors', async ({ app }) => {
    await app.page.goto('/' + name + '.html');
    const link = app.page.locator('.otherlogin a');
    await expect(link).toBeVisible();
    const contained = () => link.evaluate(element => {
      const card = element.closest('.loginform').getBoundingClientRect();
      const bounds = element.getBoundingClientRect();
      return bounds.left >= card.left && bounds.right <= card.right && bounds.bottom < card.bottom;
    });
    expect(await contained()).toBe(true);
    await app.page.locator('.flow-auth-submit').click();
    await expect(app.page.locator('.field-error').first()).not.toBeEmpty();
    expect(await contained()).toBe(true);
    await noOverflow(app.page);
  });
}

test('public registration sends a consumer role and explains merchant onboarding', async ({ app }) => {
  let submitted;
  app.on('POST', '/users/register', ({ call, respond }) => {
    submitted = call.body;
    return respond({ msg: '演示校验响应' }, 400);
  });
  await app.page.goto('/register.html');
  await expect(app.page.getByText(/平台审核通过后即可管理自己的店铺/)).toBeVisible();
  await expect(app.page.getByRole('radio')).toHaveCount(0);
  await app.page.getByLabel('用户名', { exact: true }).fill('consumer-fixture');
  await app.page.getByLabel('密码', { exact: true }).fill('FixturePassword');
  await app.page.getByLabel('确认密码', { exact: true }).fill('FixturePassword');
  await app.page.getByRole('button', { name: '注册并登录' }).click();
  await expect(app.page.getByRole('alert')).toHaveText('演示校验响应');
  expect(submitted.role).toBe(1);
});
