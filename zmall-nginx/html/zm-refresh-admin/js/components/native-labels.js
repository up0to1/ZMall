// Native accessible names for Element 2 controls; no observer or reactive writes.
(function () {
    function nameControls() {
        const root = this.$el;
        if (!root || !root.querySelectorAll) return;
        const name = this.$options.name || '';
        const tag = this.$options._componentTag || '';
        if (this.$parent && !/^(ElInput|ElSelect|ElInputNumber|ElDatePicker|ElTimePicker|ElPagination|ElUpload|ElTable|ElCheckbox|ElRadio)/.test(name) && !/-page$/.test(tag) && !root.matches('.el-picker-panel,.el-time-panel')) return;
        root.querySelectorAll('input,select,textarea').forEach(input => {
            if (input.type === 'hidden' || input.getAttribute('aria-label') || input.getAttribute('aria-labelledby')) return;
            if (input.labels && input.labels.length) return;
            const form = input.closest('.el-form-item');
            const label = form && form.querySelector('.el-form-item__label');
            const named = input.closest('[aria-label]');
            const pagination = input.closest('.el-pagination');
            let text = label && label.textContent.trim().replace(/[：:]$/, '');
            if (named) text = text || named.getAttribute('aria-label');
            if (pagination) text = input.closest('.el-pagination__sizes') ? '每页记录数' : '跳转页码';
            if (input.type === 'file') text = text || '上传图片';
            if (input.type === 'checkbox' || input.type === 'radio') {
                const wrapper = input.closest('label');
                text = wrapper && wrapper.textContent.trim() || text;
                if (!text && input.closest('.el-table')) text = input.closest('thead') ? '选择本页全部记录' : '选择此行记录';
            }
            // Distinguish both ends of ranges and date/time panel inputs.
            const placeholder = input.getAttribute('placeholder');
            if (placeholder && (!text || /开始|结束|日期|时间/.test(placeholder))) text = text ? text + '，' + placeholder : placeholder;
            if (!text && input.closest('.el-picker-panel,.el-time-panel')) {
                const panel = input.closest('.el-picker-panel,.el-time-panel');
                const position = Array.from(panel.querySelectorAll('input,select,textarea')).indexOf(input);
                text = '日期与时间选择，' + (position === 0 ? '开始值' : position === 1 ? '结束值' : '时间值');
            }
            if (text) input.setAttribute('aria-label', text);
        });
    }
    Vue.mixin({ mounted: nameControls, updated: nameControls });
})();
